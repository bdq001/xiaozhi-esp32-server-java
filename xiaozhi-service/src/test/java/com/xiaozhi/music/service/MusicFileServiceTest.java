package com.xiaozhi.music.service;

import com.xiaozhi.common.config.RuntimePathConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 音乐目录文件操作：mp3/lrc/歌单校验、落盘、歌词保存与删除联动、目录穿越防护 */
class MusicFileServiceTest {

    @TempDir
    Path tempDir;

    private MusicFileService service;
    private Path musicDir;

    @BeforeEach
    void setUp() {
        RuntimePathConfig config = new RuntimePathConfig();
        config.setDataDir(tempDir.toString());
        service = new MusicFileService(config);
        musicDir = tempDir.resolve("uploads").resolve("music");
    }

    private static byte[] mp3() {
        return new byte[]{'I', 'D', '3', 1, 2, 3, 4};
    }

    @Test
    void savesMp3LrcAndPlaylist() {
        assertThat(service.save("晴天.mp3", mp3())).isEqualTo("晴天.mp3");
        assertThat(service.save("晴天.lrc", "[00:01.00]hello".getBytes(StandardCharsets.UTF_8)))
                .isEqualTo("晴天.lrc");
        assertThat(service.save("playlist.txt", "晴天.mp3\n".getBytes(StandardCharsets.UTF_8)))
                .isEqualTo("playlist.txt");

        assertThat(Files.exists(musicDir.resolve("晴天.mp3"))).isTrue();
        assertThat(Files.exists(musicDir.resolve("晴天.lrc"))).isTrue();
        assertThat(service.readPlaylistLines()).containsExactly("晴天.mp3");
    }

    @Test
    void rejectsInvalidContentAndKeepsFilesInsideMusicDir() {
        assertThatThrownBy(() -> service.save("a.mp3", new byte[]{1, 2, 3}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不是 mp3");
        assertThatThrownBy(() -> service.save("a.txt", mp3()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("仅支持");
        assertThatThrownBy(() -> service.save("bad.lrc", new byte[]{0, 1}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("格式不正确");
        assertThatThrownBy(() -> service.save("bad.lrc", new byte[]{(byte) 0xFF, (byte) 0xFE, 1}))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("UTF-8");

        // 只取最后一段文件名，不能穿出音乐目录
        assertThat(service.save("../evil.mp3", mp3())).isEqualTo("evil.mp3");
        assertThat(Files.exists(musicDir.resolve("evil.mp3"))).isTrue();
        assertThat(Files.exists(tempDir.resolve("uploads").resolve("evil.mp3"))).isFalse();
    }

    @Test
    void saveLyricRequiresSongAndDeleteRemovesBothAndPlaylistLine() throws Exception {
        service.save("歌手 - 歌名.mp3", mp3());
        assertThatThrownBy(() -> service.saveLyric("不存在.mp3", "x".getBytes(StandardCharsets.UTF_8)))
                .hasMessageContaining("歌曲不存在");
        assertThat(service.saveLyric("歌手 - 歌名.mp3", "[00:00.00]词".getBytes(StandardCharsets.UTF_8)))
                .isEqualTo("歌手 - 歌名.lrc");
        service.writePlaylist(List.of("歌手 - 歌名.mp3"));
        assertThat(Files.exists(musicDir.resolve("歌手 - 歌名.lrc"))).isTrue();

        assertThat(service.delete("歌手 - 歌名.mp3")).isTrue();
        assertThat(Files.exists(musicDir.resolve("歌手 - 歌名.mp3"))).isFalse();
        assertThat(Files.exists(musicDir.resolve("歌手 - 歌名.lrc"))).isFalse();
        assertThat(service.readPlaylistLines()).isEmpty();
    }

    @Test
    void playlistNormalizationAppendsMp3Suffix() {
        assertThat(MusicFileService.normalizePlaylistName("晴天")).isEqualTo("晴天.mp3");
        assertThat(MusicFileService.normalizePlaylistName("晴天.MP3")).isEqualTo("晴天.MP3");
        assertThat(MusicFileService.normalizePlaylistName("  ")).isEmpty();
    }
}
