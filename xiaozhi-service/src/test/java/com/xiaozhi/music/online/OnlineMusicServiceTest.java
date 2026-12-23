package com.xiaozhi.music.online;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.xiaozhi.common.config.RuntimePathConfig;
import com.xiaozhi.common.exception.OperationFailedException;
import com.xiaozhi.common.model.music.OnlineSong;
import com.xiaozhi.common.model.music.SongInfo;
import com.xiaozhi.music.config.MusicProperties;
import com.xiaozhi.music.service.MusicFileService;
import com.xiaozhi.music.service.MusicLibraryService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 在线搜索下载：字段兼容解析、候选无地址顺延、下载入库与歌词保存、失败不留临时文件 */
class OnlineMusicServiceTest {

    private static final String SEARCH_JSON = """
            {"result":{"songs":[
              {"id":123,"name":"晴天","ar":[{"name":"周杰伦"}],"al":{"name":"叶惠美"},"dt":269000},
              {"id":456,"name":"无版权歌","artists":[{"name":"某人"}],"album":{"name":"某专辑"},"duration":1000}
            ]}}
            """;

    @TempDir
    Path tempDir;

    private HttpServer server;
    private MusicProperties props;
    private MusicLibraryService library;
    private NeteaseStyleMusicProvider provider;
    private OnlineMusicService service;
    private Path musicDir;
    private final AtomicInteger searchRequests = new AtomicInteger();
    private final AtomicReference<String> audioBody = new AtomicReference<>("ID3fake-mp3-content");

    @BeforeEach
    void setUp() throws IOException {
        RuntimePathConfig config = new RuntimePathConfig();
        config.setDataDir(tempDir.toString());
        MusicFileService fileService = new MusicFileService(config);
        props = new MusicProperties();
        props.getOnline().setEnabled(true);
        library = new MusicLibraryService(config, fileService, props);
        musicDir = tempDir.resolve("uploads").resolve("music");

        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/search", exchange -> {
            searchRequests.incrementAndGet();
            respond(exchange, 200, SEARCH_JSON.getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/song/url/v1", exchange -> {
            String query = exchange.getRequestURI().getQuery();
            if (query != null && query.contains("id=123")) {
                String body = "{\"data\":[{\"url\":\"http://127.0.0.1:" + port + "/audio.mp3\"}]}";
                respond(exchange, 200, body.getBytes(StandardCharsets.UTF_8));
            } else {
                respond(exchange, 200, "{\"data\":[{\"url\":null}]}".getBytes(StandardCharsets.UTF_8));
            }
        });
        server.createContext("/song/url", exchange ->
                respond(exchange, 200, "{\"data\":[{\"url\":null}]}".getBytes(StandardCharsets.UTF_8)));
        server.createContext("/lyric", exchange -> {
            String body = "{\"lrc\":{\"lyric\":\"[00:01.00]故事的小黄花\\n\"}}";
            respond(exchange, 200, body.getBytes(StandardCharsets.UTF_8));
        });
        server.createContext("/audio.mp3", exchange ->
                respond(exchange, 200, audioBody.get().getBytes(StandardCharsets.UTF_8)));
        server.start();

        props.getOnline().setBaseUrl("http://127.0.0.1:" + port);
        provider = new NeteaseStyleMusicProvider(props);
        service = new OnlineMusicService(props, library, fileService, List.of(provider));
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    private static void respond(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    @Test
    void searchParsesBothArtistAndAlbumFieldShapes() {
        assertThat(service.isAvailable()).isTrue();
        List<OnlineSong> songs = service.search("晴天");

        assertThat(songs).hasSize(2);
        OnlineSong first = songs.get(0);
        assertThat(first.id()).isEqualTo("123");
        assertThat(first.source()).isEqualTo("netease");
        assertThat(first.title()).isEqualTo("晴天");
        assertThat(first.artist()).isEqualTo("周杰伦");
        assertThat(first.album()).isEqualTo("叶惠美");
        assertThat(first.durationMs()).isEqualTo(269000);
        OnlineSong second = songs.get(1);
        assertThat(second.artist()).isEqualTo("某人");
        assertThat(second.album()).isEqualTo("某专辑");
        assertThat(second.durationMs()).isEqualTo(1000);
    }

    @Test
    void searchAndDownloadSavesMp3AndLyricThenHitsLocalCache() throws Exception {
        SongInfo song = service.searchAndDownload("晴天");

        assertThat(song.fileName()).isEqualTo("周杰伦 - 晴天.mp3");
        assertThat(song.title()).isEqualTo("晴天");
        assertThat(song.artist()).isEqualTo("周杰伦");
        assertThat(song.hasLyrics()).isTrue();
        assertThat(Files.exists(musicDir.resolve("周杰伦 - 晴天.mp3"))).isTrue();
        assertThat(Files.readString(musicDir.resolve("周杰伦 - 晴天.lrc"), StandardCharsets.UTF_8))
                .contains("故事的小黄花");
        assertThat(library.findByFileName("周杰伦 - 晴天.mp3")).isNotNull();

        int requestsBefore = searchRequests.get();
        SongInfo again = service.searchAndDownload("晴天");
        assertThat(again.fileName()).isEqualTo(song.fileName());
        assertThat(searchRequests.get()).isEqualTo(requestsBefore);
    }

    @Test
    void candidateWithoutPlayableUrlFailsWithReadableMessage() {
        assertThatThrownBy(() -> service.download(new OnlineSong("456", "netease", "无版权歌", "某人", "某专辑", 1000)))
                .isInstanceOf(OperationFailedException.class)
                .hasMessageContaining("没有找到《无版权歌》的可播放版本");
    }

    @Test
    void nonMp3DownloadIsRejectedAndTempFileCleaned() {
        audioBody.set("<html>not mp3</html>");

        assertThatThrownBy(() -> service.download(new OnlineSong("123", "netease", "晴天", "周杰伦", "叶惠美", 269000)))
                .isInstanceOf(OperationFailedException.class)
                .hasMessageContaining("不是 mp3");

        assertThat(Files.exists(musicDir.resolve("周杰伦 - 晴天.mp3"))).isFalse();
        try (var files = Files.list(musicDir)) {
            assertThat(files.map(path -> path.getFileName().toString()))
                    .noneMatch(name -> name.startsWith(".downloading-"));
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    void notConfiguredThrowsIllegalArgument() {
        props.getOnline().setEnabled(false);
        assertThat(service.isAvailable()).isFalse();
        assertThatThrownBy(() -> service.search("晴天"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未配置");
        assertThatThrownBy(() -> service.searchAndDownload("晴天"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未配置");
    }
}
