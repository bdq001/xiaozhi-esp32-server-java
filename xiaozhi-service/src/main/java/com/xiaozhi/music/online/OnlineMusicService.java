package com.xiaozhi.music.online;

import com.xiaozhi.common.exception.OperationFailedException;
import com.xiaozhi.common.model.music.OnlineSong;
import com.xiaozhi.common.model.music.OnlineTrack;
import com.xiaozhi.common.model.music.SongInfo;
import com.xiaozhi.music.config.MusicProperties;
import com.xiaozhi.music.service.MusicFileService;
import com.xiaozhi.music.service.MusicLibraryService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.text.Normalizer;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 在线搜索与下载编排：搜索结果 → 下载到临时文件 → 校验 mp3 文件头 → 原子移动入库 → 保存歌词 → 曲库缓存失效。
 * 下载即缓存；同名文件已存在时直接复用，不覆盖。供 dialogue 语音点播兜底与 server 管理接口共用。
 */
@Slf4j
@Service
public class OnlineMusicService {

    private static final String USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36";
    private static final int MAX_FILE_NAME_BASE_CHARS = 96;

    private final MusicProperties musicProperties;
    private final MusicLibraryService musicLibraryService;
    private final MusicFileService musicFileService;
    private final List<OnlineMusicProvider> providers;
    private final ConcurrentHashMap<String, Object> downloadLocks = new ConcurrentHashMap<>();

    public OnlineMusicService(MusicProperties musicProperties, MusicLibraryService musicLibraryService,
                              MusicFileService musicFileService, List<OnlineMusicProvider> providers) {
        this.musicProperties = musicProperties;
        this.musicLibraryService = musicLibraryService;
        this.musicFileService = musicFileService;
        this.providers = providers;
    }

    /** 在线能力是否可用（总开关打开且对应适配器已配置地址） */
    public boolean isAvailable() {
        return findConfiguredProvider() != null;
    }

    public String providerName() {
        return musicProperties.getOnline().getProvider();
    }

    /** 在线搜索；未配置抛出 IllegalArgumentException，服务异常抛出 OperationFailedException */
    public List<OnlineSong> search(String keyword) {
        String kw = keyword == null ? "" : keyword.trim();
        if (kw.isEmpty()) {
            throw new IllegalArgumentException("请先输入要搜索的歌曲名称");
        }
        OnlineMusicProvider provider = requireProvider();
        List<OnlineSong> songs = provider.search(kw, Math.max(1, musicProperties.getOnline().getSearchLimit()));
        return songs == null ? List.of() : songs;
    }

    /**
     * 语音点播的在线兜底：本地已有直接返回；否则搜索 → 选最佳候选 → 下载入库。
     * 同一关键词并发调用只下载一次。
     */
    public SongInfo searchAndDownload(String keyword) {
        String kw = keyword == null ? "" : keyword.trim();
        if (kw.isEmpty()) {
            throw new IllegalArgumentException("请先告诉我要找什么歌");
        }
        List<SongInfo> localHits = musicLibraryService.search(kw);
        if (!localHits.isEmpty()) {
            return localHits.get(0);
        }
        requireProvider();
        String lockKey = MusicLibraryService.normalizeText(kw);
        if (lockKey.isEmpty()) {
            lockKey = kw;
        }
        Object lock = downloadLocks.computeIfAbsent(lockKey, k -> new Object());
        try {
            synchronized (lock) {
                localHits = musicLibraryService.search(kw);
                if (!localHits.isEmpty()) {
                    return localHits.get(0);
                }
                OnlineMusicProvider provider = requireProvider();
                List<OnlineSong> songs = provider.search(kw, Math.max(1, musicProperties.getOnline().getSearchLimit()));
                if (songs == null || songs.isEmpty()) {
                    throw new IllegalArgumentException("网上没有找到《" + kw + "》");
                }
                OperationFailedException lastFailure = null;
                for (OnlineSong candidate : songs) {
                    try {
                        return downloadCandidate(provider, candidate);
                    } catch (OperationFailedException e) {
                        lastFailure = e;
                        log.warn("在线下载候选歌曲失败: {}", candidate.title(), e);
                    }
                }
                throw lastFailure != null ? lastFailure
                        : new OperationFailedException("这首歌下载失败了，稍后再试试吧");
            }
        } finally {
            downloadLocks.remove(lockKey, lock);
        }
    }

    /** Web 管理端下载指定搜索结果入库；同名文件已存在直接复用 */
    public SongInfo download(OnlineSong song) {
        OnlineMusicProvider provider = requireProvider();
        if (song == null || !StringUtils.hasText(song.id()) || !StringUtils.hasText(song.title())) {
            throw new IllegalArgumentException("歌曲信息不完整");
        }
        return downloadCandidate(provider, song);
    }

    private OnlineMusicProvider requireProvider() {
        OnlineMusicProvider provider = findConfiguredProvider();
        if (provider == null) {
            throw new IllegalArgumentException("在线音乐源未配置，请先在配置里设置 xiaozhi.music.online.base-url");
        }
        return provider;
    }

    private OnlineMusicProvider findConfiguredProvider() {
        MusicProperties.Online online = musicProperties.getOnline();
        if (!online.isEnabled()) {
            return null;
        }
        String wanted = online.getProvider();
        for (OnlineMusicProvider provider : providers) {
            if (provider.name().equalsIgnoreCase(wanted)) {
                return provider.isConfigured() ? provider : null;
            }
        }
        if (providers.size() == 1 && providers.get(0).isConfigured()) {
            return providers.get(0);
        }
        return null;
    }

    private SongInfo downloadCandidate(OnlineMusicProvider provider, OnlineSong song) {
        String title = song.title() == null ? "" : song.title().trim();
        String artist = song.artist() == null ? "" : song.artist().trim();
        if (title.isEmpty()) {
            throw new IllegalArgumentException("歌曲名称无效");
        }
        String fileName = buildFileName(artist, title);
        SongInfo existing = musicLibraryService.findByFileName(fileName);
        if (existing != null) {
            return existing;
        }
        OnlineTrack track = provider.resolve(song);
        if (track == null || !StringUtils.hasText(track.audioUrl())) {
            throw new OperationFailedException("没有找到《" + title + "》的可播放版本（可能需要会员或已下架）");
        }
        Path temp = null;
        try {
            Path dir = musicLibraryService.musicDir();
            Files.createDirectories(dir);
            temp = dir.resolve(".downloading-" + UUID.randomUUID() + ".part");
            downloadAudio(track.audioUrl(), temp);
            long size = Files.size(temp);
            if (size <= 0) {
                throw new OperationFailedException("这首歌下载失败了，稍后再试试吧");
            }
            if (size > musicProperties.getOnline().getMaxSizeBytes()) {
                throw new OperationFailedException("歌曲文件超过大小限制，下载已取消");
            }
            if (!MusicFileService.isMp3(readHeader(temp))) {
                throw new OperationFailedException("下载到的文件不是 mp3，无法入库");
            }
            Path target = musicFileService.resolveInMusicDir(fileName);
            if (Files.exists(target)) {
                Files.deleteIfExists(temp);
                temp = null;
            } else {
                try {
                    Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                }
                temp = null;
            }
            saveLyricIfAbsent(fileName, track.lyricText());
            musicLibraryService.invalidate();
            SongInfo saved = musicLibraryService.findByFileName(fileName);
            if (saved != null) {
                return saved;
            }
            return new SongInfo(fileName, title, artist, size, Files.getLastModifiedTime(target).toMillis(),
                    StringUtils.hasText(track.lyricText()), musicLibraryService.playlist().contains(fileName));
        } catch (OperationFailedException | IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            log.warn("下载并保存在线歌曲失败: {}", fileName, e);
            throw new OperationFailedException("这首歌下载失败了，稍后再试试吧", e);
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // 临时文件清理失败不影响主流程
                }
            }
        }
    }

    private void downloadAudio(String audioUrl, Path temp) {
        long maxBytes = musicProperties.getOnline().getMaxSizeBytes();
        long timeoutMs = Math.max(1000, musicProperties.getOnline().getDownloadTimeoutMs());
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        URI uri;
        try {
            uri = URI.create(audioUrl);
        } catch (IllegalArgumentException e) {
            throw new OperationFailedException("音频下载地址无效", e);
        }
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofMillis(Math.min(timeoutMs, 15000)))
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .build();
            HttpRequest request = HttpRequest.newBuilder(uri)
                    .GET()
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "*/*")
                    .build();
            HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() != 200) {
                throw new OperationFailedException("音乐下载失败，状态码: " + response.statusCode());
            }
            long total = 0;
            try (InputStream in = response.body();
                 OutputStream out = Files.newOutputStream(temp, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                         StandardOpenOption.TRUNCATE_EXISTING)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    total += read;
                    if (total > maxBytes) {
                        throw new OperationFailedException("歌曲文件超过大小限制，下载已取消");
                    }
                    if (System.nanoTime() > deadline) {
                        throw new OperationFailedException("下载音乐超时，请稍后再试");
                    }
                    out.write(buffer, 0, read);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OperationFailedException("音乐下载被中断", e);
        } catch (IOException e) {
            throw new OperationFailedException("音乐下载失败，请检查网络后重试", e);
        }
    }

    private void saveLyricIfAbsent(String mp3FileName, String lyricText) {
        if (!StringUtils.hasText(lyricText)) {
            return;
        }
        byte[] bytes = lyricText.getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0 || bytes.length > MusicFileService.MAX_TEXT_BYTES) {
            return;
        }
        for (byte b : bytes) {
            if (b == 0) {
                return;
            }
        }
        try {
            Path lyricPath = musicFileService.resolveInMusicDir(MusicFileService.lyricNameOf(mp3FileName));
            if (Files.exists(lyricPath)) {
                return;
            }
            Files.write(lyricPath, bytes);
        } catch (IOException e) {
            log.warn("保存在线歌词失败: {}", mp3FileName, e);
        }
    }

    private static byte[] readHeader(Path file) throws IOException {
        byte[] header = new byte[3];
        try (InputStream in = Files.newInputStream(file)) {
            int read = in.readNBytes(header, 0, header.length);
            if (read < 2) {
                return new byte[0];
            }
            if (read == 3) {
                return header;
            }
            byte[] shortHeader = new byte[read];
            System.arraycopy(header, 0, shortHeader, 0, read);
            return shortHeader;
        }
    }

    /** 歌手 - 歌名.mp3；非法字符去掉，限长，防止隐藏文件 */
    static String buildFileName(String artist, String title) {
        String base = StringUtils.hasText(artist) ? artist.trim() + " - " + title.trim() : title.trim();
        base = sanitize(base);
        if (base.isEmpty()) {
            base = "未知歌曲";
        }
        if (base.length() > MAX_FILE_NAME_BASE_CHARS) {
            base = base.substring(0, MAX_FILE_NAME_BASE_CHARS).strip();
        }
        return base + ".mp3";
    }

    private static String sanitize(String value) {
        String nfkc = Normalizer.normalize(value, Normalizer.Form.NFKC);
        StringBuilder sb = new StringBuilder(nfkc.length());
        for (int i = 0; i < nfkc.length(); i++) {
            char c = nfkc.charAt(i);
            if (c < 0x20 || "\\/:*?\"<>|".indexOf(c) >= 0) {
                continue;
            }
            sb.append(c);
        }
        String out = sb.toString().replaceAll("\\s+", " ").strip();
        while (out.startsWith(".")) {
            out = out.substring(1).strip();
        }
        return out;
    }
}
