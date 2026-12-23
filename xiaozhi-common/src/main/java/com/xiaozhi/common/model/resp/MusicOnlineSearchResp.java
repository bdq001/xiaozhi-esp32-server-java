package com.xiaozhi.common.model.resp;

import com.xiaozhi.common.model.music.OnlineSong;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

@Schema(description = "在线音乐搜索结果")
public record MusicOnlineSearchResp(
        @Schema(description = "在线音乐源是否已配置可用") boolean enabled,
        @Schema(description = "当前在线音乐源适配器名") String provider,
        @Schema(description = "搜索结果") List<OnlineSong> items) {
}
