package com.xiaozhi.common.model.req;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.util.List;

@Data
@Schema(description = "保存音乐播放列表请求")
public class MusicPlaylistReq {

    @Schema(description = "按播放顺序排列的歌曲文件名列表", requiredMode = Schema.RequiredMode.REQUIRED)
    @NotNull(message = "歌曲列表不能为空")
    private List<String> songs;
}
