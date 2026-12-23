package com.xiaozhi.common.model.req;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

@Data
@Schema(description = "在线音乐下载请求：传 id 按指定搜索结果下载，或只传 keyword 自动搜索并选第一首")
public class MusicOnlineDownloadReq {

    @Schema(description = "在线音乐源中的歌曲 id")
    private String id;

    @Schema(description = "来源适配器名")
    private String source;

    @Schema(description = "歌曲名称")
    private String title;

    @Schema(description = "歌手")
    private String artist;

    @Schema(description = "专辑")
    private String album;

    @Schema(description = "时长（毫秒）")
    private Long durationMs;

    @Schema(description = "按关键词自动搜索并下载第一首")
    private String keyword;
}
