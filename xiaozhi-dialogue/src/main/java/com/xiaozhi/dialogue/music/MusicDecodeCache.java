package com.xiaozhi.dialogue.music;

import com.xiaozhi.common.Speech;
import com.xiaozhi.music.config.MusicProperties;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * 已解码歌曲的 LRU 缓存：连播与预解码复用，按文件修改时间与大小校验是否过期。
 */
@Component
public class MusicDecodeCache {

    private final int maxEntries;
    private final LinkedHashMap<String, Entry> cache;

    public MusicDecodeCache(MusicProperties musicProperties) {
        this.maxEntries = Math.max(1, musicProperties.getDecodeCacheSize());
        this.cache = new LinkedHashMap<>(8, 0.75f, true);
    }

    public synchronized List<Speech> get(String fileName, Path path) {
        Entry entry = cache.get(fileName);
        if (entry == null) {
            return null;
        }
        try {
            if (entry.modifiedAt() == Files.getLastModifiedTime(path).toMillis() && entry.size() == Files.size(path)) {
                return entry.speeches();
            }
        } catch (IOException e) {
            // 文件属性读不到按缓存失效处理
        }
        cache.remove(fileName);
        return null;
    }

    public synchronized void put(String fileName, Path path, List<Speech> speeches) {
        try {
            Entry entry = new Entry(Files.getLastModifiedTime(path).toMillis(), Files.size(path),
                    List.copyOf(speeches));
            cache.put(fileName, entry);
            while (cache.size() > maxEntries) {
                String eldest = cache.keySet().iterator().next();
                cache.remove(eldest);
            }
        } catch (IOException e) {
            // 文件属性读不到则不缓存
        }
    }

    public synchronized void remove(String fileName) {
        cache.remove(fileName);
    }

    public synchronized void clear() {
        cache.clear();
    }

    private record Entry(long modifiedAt, long size, List<Speech> speeches) {
    }
}
