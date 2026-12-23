package com.xiaozhi.music;

import cn.dev33.satoken.annotation.SaCheckPermission;
import com.xiaozhi.common.annotation.AuditLog;
import com.xiaozhi.common.model.music.OnlineSong;
import com.xiaozhi.common.model.music.SongInfo;
import com.xiaozhi.common.model.req.MusicOnlineDownloadReq;
import com.xiaozhi.common.model.req.MusicPlaylistReq;
import com.xiaozhi.common.model.resp.MusicLibraryResp;
import com.xiaozhi.common.model.resp.MusicOnlineSearchResp;
import com.xiaozhi.common.web.ApiResponse;
import com.xiaozhi.music.config.MusicProperties;
import com.xiaozhi.music.online.OnlineMusicService;
import com.xiaozhi.music.service.MusicFileService;
import com.xiaozhi.music.service.MusicLibraryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import jakarta.validation.Valid;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * 音乐管理：本地曲库的上传/删除/歌词/歌单/试听，以及在线搜索下载入库。
 */
@RestController
@RequestMapping("/api/file")
@Tag(name = "音乐控制器", description = "音乐曲库与在线音乐相关操作")
public class MusicController {

    private static final MediaType AUDIO_MPEG = MediaType.parseMediaType("audio/mpeg");

    @Resource
    private MusicFileService musicFileService;

    @Resource
    private MusicLibraryService musicLibraryService;

    @Resource
    private OnlineMusicService onlineMusicService;

    @Resource
    private MusicProperties musicProperties;

    @GetMapping("/music")
    @SaCheckPermission("system:music:api:list")
    @Operation(summary = "获取本地曲库", description = "返回曲库歌曲列表与歌单顺序")
    public ApiResponse<MusicLibraryResp> listMusic() {
        return ApiResponse.success(new MusicLibraryResp(
                musicLibraryService.listSongs(), musicLibraryService.playlist(), onlineMusicService.isAvailable()));
    }

    @PostMapping("/music")
    @ResponseBody
    @SaCheckPermission("system:music:api:upload")
    @AuditLog(module = "音乐管理", operation = "上传音乐")
    @Operation(summary = "上传音乐文件", description = "支持 mp3、lrc 歌词与 playlist.txt，校验扩展名、文件头/文本与大小")
    public ApiResponse<String> uploadMusic(
            @Parameter(description = "上传的音乐文件") @RequestParam("file") MultipartFile file) {
        String saved = musicFileService.save(file.getOriginalFilename(), readBytes(file));
        musicLibraryService.invalidate();
        return ApiResponse.success("上传成功", saved);
    }

    @PostMapping("/music/lyric")
    @ResponseBody
    @SaCheckPermission("system:music:api:upload")
    @AuditLog(module = "音乐管理", operation = "上传歌词")
    @Operation(summary = "上传歌词", description = "给已有歌曲上传或替换同名 .lrc 歌词")
    public ApiResponse<String> uploadLyric(
            @Parameter(description = "对应的歌曲文件名") @RequestParam("name") String name,
            @Parameter(description = "歌词 .lrc 文件") @RequestParam("file") MultipartFile file) {
        String saved = musicFileService.saveLyric(name, readBytes(file));
        musicLibraryService.invalidate();
        return ApiResponse.success("歌词上传成功", saved);
    }

    @DeleteMapping("/music")
    @SaCheckPermission("system:music:api:delete")
    @AuditLog(module = "音乐管理", operation = "删除音乐")
    @Operation(summary = "删除歌曲", description = "删除歌曲及其同名歌词，并从歌单中移除")
    public ApiResponse<Void> deleteMusic(
            @Parameter(description = "歌曲文件名") @RequestParam("name") String name) {
        boolean deleted = musicFileService.delete(name);
        musicLibraryService.invalidate();
        if (!deleted) {
            throw new IllegalArgumentException("歌曲不存在");
        }
        return ApiResponse.success("删除成功");
    }

    @GetMapping("/music/playlist")
    @SaCheckPermission("system:music:api:list")
    @Operation(summary = "获取歌单", description = "按播放顺序返回歌单里的文件名")
    public ApiResponse<List<String>> getPlaylist() {
        return ApiResponse.success(musicLibraryService.playlist());
    }

    @PutMapping("/music/playlist")
    @SaCheckPermission("system:music:api:playlist")
    @AuditLog(module = "音乐管理", operation = "保存歌单")
    @Operation(summary = "保存歌单", description = "按传入顺序写入 playlist.txt，自动过滤不存在的文件")
    public ApiResponse<List<String>> savePlaylist(@Valid @RequestBody MusicPlaylistReq req) {
        return ApiResponse.success("保存成功", musicLibraryService.savePlaylist(req.getSongs()));
    }

    @GetMapping("/music/online/search")
    @SaCheckPermission("system:music:api:online:search")
    @Operation(summary = "在线搜索音乐", description = "在线源未配置时 enabled=false 且 items 为空")
    public ApiResponse<MusicOnlineSearchResp> searchOnline(
            @Parameter(description = "搜索关键词") @RequestParam("keyword") String keyword) {
        if (!onlineMusicService.isAvailable()) {
            return ApiResponse.success(new MusicOnlineSearchResp(
                    false, musicProperties.getOnline().getProvider(), List.of()));
        }
        return ApiResponse.success(new MusicOnlineSearchResp(
                true, onlineMusicService.providerName(), onlineMusicService.search(keyword)));
    }

    @PostMapping("/music/online/download")
    @SaCheckPermission("system:music:api:online:download")
    @AuditLog(module = "音乐管理", operation = "在线下载音乐")
    @Operation(summary = "在线下载音乐入库", description = "按指定搜索结果下载到本地曲库；不传 id 时按 keyword 自动搜索选第一首")
    public ApiResponse<SongInfo> downloadOnline(@Valid @RequestBody MusicOnlineDownloadReq req) {
        SongInfo song;
        if (StringUtils.hasText(req.getId())) {
            song = onlineMusicService.download(new OnlineSong(
                    req.getId(), req.getSource(), req.getTitle(), req.getArtist(), req.getAlbum(),
                    req.getDurationMs() == null ? 0 : req.getDurationMs()));
        } else if (StringUtils.hasText(req.getKeyword())) {
            song = onlineMusicService.searchAndDownload(req.getKeyword());
        } else {
            throw new IllegalArgumentException("请指定要下载的歌曲");
        }
        return ApiResponse.success("下载成功", song);
    }

    @GetMapping("/music/stream")
    @SaCheckPermission("system:music:api:list")
    @Operation(summary = "试听音乐", description = "流式返回本地曲库中的 mp3 文件，供页面 audio 播放")
    public ResponseEntity<org.springframework.core.io.Resource> streamMusic(
            @Parameter(description = "歌曲文件名") @RequestParam("name") String name) {
        String fileName = MusicFileService.baseName(name);
        if (!StringUtils.hasText(fileName) || !fileName.toLowerCase(Locale.ROOT).endsWith(".mp3")) {
            throw new IllegalArgumentException("文件名无效");
        }
        Path path = musicFileService.resolveInMusicDir(fileName);
        if (!Files.isRegularFile(path)) {
            throw new IllegalArgumentException("歌曲不存在");
        }
        org.springframework.core.io.Resource resource = new FileSystemResource(path);
        return ResponseEntity.ok()
                .contentType(AUDIO_MPEG)
                .body(resource);
    }

    private static byte[] readBytes(MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("上传文件不能为空");
        }
        try {
            return file.getBytes();
        } catch (IOException e) {
            throw new IllegalArgumentException("上传文件读取失败", e);
        }
    }
}
