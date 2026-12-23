package com.xiaozhi.common.model.music;

/**
 * 曲库中的一首歌（本地 mp3 文件视角）。
 * title/artist 来自文件名约定：`歌名.mp3` 或 `歌手 - 歌名.mp3`。
 */
public record SongInfo(
        String fileName,
        String title,
        String artist,
        long sizeBytes,
        long modifiedAt,
        boolean hasLyrics,
        boolean inPlaylist) {
}
