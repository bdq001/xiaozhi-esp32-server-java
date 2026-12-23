package com.xiaozhi.music.service;

import com.xiaozhi.common.config.RuntimePathConfig;
import com.xiaozhi.common.model.music.LyricLine;
import com.xiaozhi.common.model.music.SongInfo;
import com.xiaozhi.music.config.MusicProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 本地曲库扫描与查询：列出歌曲、按关键词匹配点播、读取歌单与 LRC 歌词。
 * 目录快照带短 TTL 缓存（跨进程上传后最多延迟几秒可见），本进程写入后主动失效。
 */
@Slf4j
@Service
public class MusicLibraryService {

    private static final int SEARCH_LIMIT = 5;
    private static final long SNAPSHOT_TTL_MS = 2000;
    private static final int MAX_LYRIC_LINES = 500;
    private static final Pattern TIME_TAG = Pattern.compile("\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?\\]");

    private final RuntimePathConfig runtimePathConfig;
    private final MusicFileService musicFileService;
    private final MusicProperties musicProperties;
    private volatile Snapshot snapshot;

    public MusicLibraryService(RuntimePathConfig runtimePathConfig, MusicFileService musicFileService,
                               MusicProperties musicProperties) {
        this.runtimePathConfig = runtimePathConfig;
        this.musicFileService = musicFileService;
        this.musicProperties = musicProperties;
    }

    /** 曲库目录（不保证已创建） */
    public Path musicDir() {
        return runtimePathConfig.resolveMusicDir();
    }

    public void invalidate() {
        snapshot = null;
    }

    public List<SongInfo> listSongs() {
        return snapshot().songs();
    }

    public List<String> playlist() {
        return snapshot().playlist();
    }

    /** 默认播放队列：歌单非空用歌单顺序，否则按文件名排序的全曲库 */
    public List<String> defaultQueue() {
        Snapshot current = snapshot();
        if (!current.playlist().isEmpty()) {
            return current.playlist();
        }
        return current.songs().stream().map(SongInfo::fileName).toList();
    }

    public SongInfo findByFileName(String fileName) {
        String name = MusicFileService.baseName(fileName);
        if (!StringUtils.hasText(name) || !name.toLowerCase(Locale.ROOT).endsWith(".mp3")) {
            return null;
        }
        return snapshot().byName().get(name);
    }

    /** 歌曲对应的本地文件；文件不存在或名字非法返回 null */
    public Path songPath(SongInfo song) {
        if (song == null || !StringUtils.hasText(song.fileName())) {
            return null;
        }
        try {
            Path path = musicFileService.resolveInMusicDir(song.fileName());
            return Files.isRegularFile(path) ? path : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 按关键词搜索本地曲库：完全相等 > 前缀 > 包含 > 歌手 > 文件名，最多返回 5 个候选 */
    public List<SongInfo> search(String keyword) {
        String kw = normalizeText(keyword);
        if (kw.isEmpty()) {
            return List.of();
        }
        List<ScoredSong> scored = new ArrayList<>();
        for (SongInfo song : snapshot().songs()) {
            String title = normalizeText(song.title());
            String artist = normalizeText(song.artist());
            String file = normalizeText(stripExtension(song.fileName()));
            int rank = matchRank(kw, title, artist, file);
            if (rank <= 0) {
                continue;
            }
            double ratio = (double) kw.length() / Math.max(1, title.length());
            scored.add(new ScoredSong(song, rank, ratio));
        }
        scored.sort(Comparator.comparingInt(ScoredSong::rank)
                .thenComparing(Comparator.comparingDouble(ScoredSong::ratio).reversed())
                .thenComparing(s -> s.song().fileName()));
        return scored.stream().limit(SEARCH_LIMIT).map(ScoredSong::song).toList();
    }

    /** 保存歌单：规整扩展名、去重、过滤目录里不存在的文件 */
    public List<String> savePlaylist(List<String> fileNames) {
        LinkedHashSet<String> normalized = new LinkedHashSet<>();
        if (fileNames != null) {
            for (String raw : fileNames) {
                String name = MusicFileService.normalizePlaylistName(raw);
                if (!name.isEmpty()) {
                    normalized.add(name);
                }
            }
        }
        List<String> existing = new ArrayList<>();
        for (String name : normalized) {
            try {
                if (Files.isRegularFile(musicFileService.resolveInMusicDir(name))) {
                    existing.add(name);
                }
            } catch (IllegalArgumentException e) {
                // 非法文件名直接丢弃，不进歌单
            }
        }
        musicFileService.writePlaylist(existing);
        invalidate();
        return existing;
    }

    /** 读取并解析歌曲同名 .lrc；没有歌词或解析失败返回空列表 */
    public List<LyricLine> readLyrics(String mp3FileName) {
        String name = MusicFileService.baseName(mp3FileName);
        if (!StringUtils.hasText(name) || !name.toLowerCase(Locale.ROOT).endsWith(".mp3")) {
            return List.of();
        }
        Path path;
        try {
            path = musicFileService.resolveInMusicDir(MusicFileService.lyricNameOf(name));
        } catch (IllegalArgumentException e) {
            return List.of();
        }
        if (!Files.isRegularFile(path)) {
            return List.of();
        }
        try {
            if (Files.size(path) > MusicFileService.MAX_TEXT_BYTES) {
                return List.of();
            }
            String raw = Files.readString(path, StandardCharsets.UTF_8);
            return parseLyricText(raw, musicProperties.getLyricLineMaxChars());
        } catch (IOException e) {
            log.warn("读取歌词文件失败: {}", name, e);
            return List.of();
        }
    }

    /**
     * 解析 LRC 文本：支持 [mm:ss.xx] / [mm:ss.xxx] / [mm:ss]，一行多个时间标签展开成多行；
     * 忽略没有时间标签的行与元信息（[ti:] 等不匹配时间正则）；空文本行丢弃；按时间排序。
     */
    public static List<LyricLine> parseLyricText(String raw, int maxChars) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String text = raw.charAt(0) == '\uFEFF' ? raw.substring(1) : raw;
        int limit = Math.max(10, maxChars);
        List<LyricLine> lines = new ArrayList<>();
        for (String rawLine : text.split("\\R")) {
            String line = rawLine.strip();
            if (line.isEmpty()) {
                continue;
            }
            Matcher matcher = TIME_TAG.matcher(line);
            List<Long> times = new ArrayList<>();
            int lastEnd = 0;
            while (matcher.find()) {
                times.add(toMillis(matcher));
                lastEnd = matcher.end();
            }
            if (times.isEmpty()) {
                continue;
            }
            String lyric = line.substring(lastEnd).trim();
            if (lyric.isEmpty()) {
                continue;
            }
            if (lyric.length() > limit) {
                lyric = lyric.substring(0, limit);
            }
            for (Long timeMs : times) {
                lines.add(new LyricLine(timeMs, lyric));
            }
        }
        lines.sort(Comparator.comparingLong(LyricLine::timeMs));
        if (lines.size() > MAX_LYRIC_LINES) {
            return List.copyOf(lines.subList(0, MAX_LYRIC_LINES));
        }
        return List.copyOf(lines);
    }

    /** 规范化文本用于匹配：NFKC（全角转半角）、小写，只保留字母与数字（含汉字） */
    public static String normalizeText(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String nfkc = Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        StringBuilder sb = new StringBuilder(nfkc.length());
        for (int i = 0; i < nfkc.length(); i++) {
            char c = nfkc.charAt(i);
            if (Character.isLetterOrDigit(c)) {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static int matchRank(String kw, String title, String artist, String file) {
        if (title.equals(kw) || file.equals(kw) || (artist + title).equals(kw)) {
            return 1;
        }
        if (title.startsWith(kw) || file.startsWith(kw)) {
            return 2;
        }
        if (title.contains(kw)) {
            return 3;
        }
        if (!artist.isEmpty() && artist.contains(kw)) {
            return 4;
        }
        if (file.contains(kw)) {
            return 5;
        }
        return 0;
    }

    private static long toMillis(Matcher matcher) {
        long minutes = Long.parseLong(matcher.group(1));
        long seconds = Long.parseLong(matcher.group(2));
        String frac = matcher.group(3);
        long millis = 0;
        if (frac != null && !frac.isEmpty()) {
            if (frac.length() == 1) {
                millis = Long.parseLong(frac) * 100;
            } else if (frac.length() == 2) {
                millis = Long.parseLong(frac) * 10;
            } else {
                millis = Long.parseLong(frac.substring(0, 3));
            }
        }
        return minutes * 60_000 + seconds * 1_000 + millis;
    }

    private static String stripExtension(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    private Snapshot snapshot() {
        Snapshot current = snapshot;
        long now = System.currentTimeMillis();
        if (current != null && now - current.loadedAt() < SNAPSHOT_TTL_MS) {
            return current;
        }
        synchronized (this) {
            current = snapshot;
            now = System.currentTimeMillis();
            if (current != null && now - current.loadedAt() < SNAPSHOT_TTL_MS) {
                return current;
            }
            Snapshot fresh = loadSnapshot(now);
            snapshot = fresh;
            return fresh;
        }
    }

    private Snapshot loadSnapshot(long now) {
        Path dir = runtimePathConfig.resolveMusicDir();
        List<Path> mp3Files = new ArrayList<>();
        if (Files.isDirectory(dir)) {
            try (Stream<Path> stream = Files.list(dir)) {
                stream.filter(Files::isRegularFile)
                        .filter(path -> {
                            String name = path.getFileName().toString();
                            return !name.startsWith(".") && name.toLowerCase(Locale.ROOT).endsWith(".mp3");
                        })
                        .forEach(mp3Files::add);
            } catch (IOException e) {
                log.warn("扫描音乐目录失败: {}", e.getMessage(), e);
            }
        }
        mp3Files.sort(Comparator.comparing(path -> path.getFileName().toString()));

        Set<String> existingNames = new HashSet<>();
        for (Path path : mp3Files) {
            existingNames.add(path.getFileName().toString());
        }
        List<String> playlist = new ArrayList<>();
        for (String line : musicFileService.readPlaylistLines()) {
            String name = MusicFileService.normalizePlaylistName(line);
            if (!name.isEmpty() && existingNames.contains(name) && !playlist.contains(name)) {
                playlist.add(name);
            }
        }
        Set<String> playlistSet = new HashSet<>(playlist);

        List<SongInfo> songs = new ArrayList<>();
        Map<String, SongInfo> byName = new HashMap<>();
        for (Path path : mp3Files) {
            String fileName = path.getFileName().toString();
            try {
                long size = Files.size(path);
                long modifiedAt = Files.getLastModifiedTime(path).toMillis();
                boolean hasLyrics = Files.isRegularFile(dir.resolve(MusicFileService.lyricNameOf(fileName)));
                String base = fileName.substring(0, fileName.length() - ".mp3".length()).trim();
                String artist = "";
                String title = base;
                int sep = base.indexOf(" - ");
                if (sep > 0) {
                    artist = base.substring(0, sep).trim();
                    String rest = base.substring(sep + 3).trim();
                    title = rest.isEmpty() ? base : rest;
                }
                SongInfo song = new SongInfo(fileName, title, artist, size, modifiedAt, hasLyrics, playlistSet.contains(fileName));
                songs.add(song);
                byName.put(fileName, song);
            } catch (IOException e) {
                log.warn("读取音乐文件信息失败: {}", fileName, e);
            }
        }
        return new Snapshot(now, List.copyOf(songs), Map.copyOf(byName), List.copyOf(playlist));
    }

    private record Snapshot(long loadedAt, List<SongInfo> songs, Map<String, SongInfo> byName, List<String> playlist) {
    }

    private record ScoredSong(SongInfo song, int rank, double ratio) {
    }
}
