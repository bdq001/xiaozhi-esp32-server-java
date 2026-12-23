package com.xiaozhi.common.model.music;

/** LRC 歌词的一行：时间标签转成的毫秒数 + 行文本 */
public record LyricLine(long timeMs, String text) {
}
