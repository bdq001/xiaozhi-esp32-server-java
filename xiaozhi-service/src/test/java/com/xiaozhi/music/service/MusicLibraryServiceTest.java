package com.xiaozhi.music.service;

import com.xiaozhi.common.config.RuntimePathConfig;
import com.xiaozhi.common.model.music.LyricLine;
import com.xiaozhi.common.model.music.SongInfo;
import com.xiaozhi.music.config.MusicProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 曲库扫描、匹配优先级、歌单过滤与 LRC 解析 */
class MusicLibraryServiceTest {

    @TempDir
    Path tempDir;

    private Path musicDir;
    private MusicLibraryService library;

    @BeforeEach
    void setUp() {
        RuntimePathConfig config = new RuntimePathConfig();
        config.setDataDir(tempDir.toString());
        MusicProperties props = new MusicProperties();
        MusicFileService fileService = new MusicFileService(config);
        library = new MusicLibraryService(config, fileService, props);
        musicDir = tempDir.resolve("uploads").resolve("music");
    }

    private void write(String name, String content) throws IOException {
        Files.createDirectories(musicDir);
        Files.writeString(musicDir.resolve(name), content, StandardCharsets.UTF_8);
    }

    private void writeMp3(String name) throws IOException {
        Files.createDirectories(musicDir);
        Files.write(musicDir.resolve(name), new byte[]{'I', 'D', '3', 1, 2, 3, 4});
    }

    @Test
    void listSongsParsesArtistTitleLyricsAndPlaylist() throws Exception {
        writeMp3("周杰伦 - 晴天.mp3");
        writeMp3("告白气球.mp3");
        write("周杰伦 - 晴天.lrc", "[00:01.00]故事的小黄花");
        write("playlist.txt", "告白气球.mp3\n周杰伦 - 晴天\n不存在的歌.mp3\n# 注释\n");

        List<SongInfo> songs = library.listSongs();

        assertThat(songs).extracting(SongInfo::fileName)
                .containsExactly("告白气球.mp3", "周杰伦 - 晴天.mp3");
        SongInfo qingtian = library.findByFileName("周杰伦 - 晴天.mp3");
        assertThat(qingtian.title()).isEqualTo("晴天");
        assertThat(qingtian.artist()).isEqualTo("周杰伦");
        assertThat(qingtian.hasLyrics()).isTrue();
        assertThat(qingtian.inPlaylist()).isTrue();
        SongInfo balloon = library.findByFileName("告白气球.mp3");
        assertThat(balloon.title()).isEqualTo("告白气球");
        assertThat(balloon.artist()).isEmpty();
        assertThat(balloon.hasLyrics()).isFalse();
        assertThat(library.playlist()).containsExactly("告白气球.mp3", "周杰伦 - 晴天.mp3");
        assertThat(library.defaultQueue()).containsExactly("告白气球.mp3", "周杰伦 - 晴天.mp3");
    }

    @Test
    void searchRanksExactPrefixContainsArtistAndNormalizesPunctuation() throws Exception {
        writeMp3("周杰伦 - 晴天.mp3");
        writeMp3("晴天娃娃.mp3");
        writeMp3("告白气球.mp3");
        writeMp3("林俊杰 - 江南.mp3");

        assertThat(library.search("《晴天》")).extracting(SongInfo::fileName)
                .containsExactly("周杰伦 - 晴天.mp3", "晴天娃娃.mp3");
        assertThat(library.search("晴天娃娃")).extracting(SongInfo::fileName)
                .containsExactly("晴天娃娃.mp3");
        assertThat(library.search("周杰伦")).extracting(SongInfo::fileName)
                .containsExactly("周杰伦 - 晴天.mp3");
        assertThat(library.search("江南")).extracting(SongInfo::fileName)
                .containsExactly("林俊杰 - 江南.mp3");
        assertThat(library.search("不存在")).isEmpty();
        assertThat(library.search("  ")).isEmpty();
    }

    @Test
    void readLyricsParsesMultiTagLinesAndTruncates() throws Exception {
        writeMp3("周杰伦 - 晴天.mp3");
        write("周杰伦 - 晴天.lrc", "\uFEFF[ti:晴天]\n[00:01.00]故事的小黄花\n[00:05.50][00:10.005]从出生那年就飘着\n[00:20.00]   \n");

        List<LyricLine> lines = library.readLyrics("周杰伦 - 晴天.mp3");

        assertThat(lines).containsExactly(
                new LyricLine(1000, "故事的小黄花"),
                new LyricLine(5500, "从出生那年就飘着"),
                new LyricLine(10005, "从出生那年就飘着"));
        assertThat(library.readLyrics("告白气球.mp3")).isEmpty();

        List<LyricLine> truncated = MusicLibraryService.parseLyricText("[00:00.00]一二三四五六七八九十十一", 10);
        assertThat(truncated).containsExactly(new LyricLine(0, "一二三四五六七八九十"));
    }

    @Test
    void savePlaylistNormalizesAndFiltersMissingFiles() throws Exception {
        writeMp3("告白气球.mp3");
        writeMp3("晴天.mp3");

        List<String> saved = library.savePlaylist(List.of("告白气球", "missing.mp3", "../x.mp3", "晴天.mp3", "告白气球.mp3"));

        assertThat(saved).containsExactly("告白气球.mp3", "晴天.mp3");
        library.invalidate();
        assertThat(library.playlist()).containsExactly("告白气球.mp3", "晴天.mp3");
        assertThat(library.defaultQueue()).containsExactly("告白气球.mp3", "晴天.mp3");
        assertThat(library.findByFileName("告白气球.mp3").inPlaylist()).isTrue();
        assertThat(library.findByFileName("晴天.mp3").inPlaylist()).isTrue();
    }

    @Test
    void emptyLibraryFallsBackToSortedFileNames() throws Exception {
        writeMp3("b.mp3");
        writeMp3("a.mp3");
        assertThat(library.playlist()).isEmpty();
        assertThat(library.defaultQueue()).containsExactly("a.mp3", "b.mp3");
    }
}
