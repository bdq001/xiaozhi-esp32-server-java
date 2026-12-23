package com.xiaozhi.common.model.music;

/** 在线音乐源解析出的下载信息：音频地址 + 可选 LRC 歌词文本 */
public record OnlineTrack(String audioUrl, String lyricText) {
}
