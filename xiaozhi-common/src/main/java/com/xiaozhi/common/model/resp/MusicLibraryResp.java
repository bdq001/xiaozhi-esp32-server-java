package com.xiaozhi.common.model.resp;

import com.xiaozhi.common.model.music.SongInfo;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

@Schema(description = "本地曲库与播放列表")
public record MusicLibraryResp(
        @Schema(description = "本地曲库歌曲列表") List<SongInfo> songs,
        @Schema(description = "歌单顺序（文件名列表）") List<String> playlist,
        @Schema(description = "在线音乐源是否已配置可用") boolean onlineEnabled) {
}
