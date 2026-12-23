package com.xiaozhi.common.model.music;

/** 在线搜索结果中的一首歌；id 由对应音乐源解释，durationMs 未知时为 0 */
public record OnlineSong(
        String id,
        String source,
        String title,
        String artist,
        String album,
        long durationMs) {
}
