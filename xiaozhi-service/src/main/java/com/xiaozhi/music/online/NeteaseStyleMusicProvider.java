package com.xiaozhi.music.online;

import com.fasterxml.jackson.databind.JsonNode;
import com.xiaozhi.common.exception.OperationFailedException;
import com.xiaozhi.common.model.music.OnlineSong;
import com.xiaozhi.common.model.music.OnlineTrack;
import com.xiaozhi.music.config.MusicProperties;
import com.xiaozhi.utils.JsonUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 默认在线音乐源适配器：兼容 NeteaseCloudMusicApi v4 风格接口
 * （/search、/song/url/v1、/lyric），base-url 指向部署者自建或可访问的服务。
 */
@Slf4j
@Component
public class NeteaseStyleMusicProvider implements OnlineMusicProvider {

    private static final String USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36";

    private final MusicProperties musicProperties;

    public NeteaseStyleMusicProvider(MusicProperties musicProperties) {
        this.musicProperties = musicProperties;
    }

    @Override
    public String name() {
        return "netease";
    }

    @Override
    public boolean isConfigured() {
        MusicProperties.Online online = musicProperties.getOnline();
        return online.isEnabled() && StringUtils.hasText(online.getBaseUrl());
    }

    @Override
    public List<OnlineSong> search(String keyword, int limit) {
        if (!isConfigured() || !StringUtils.hasText(keyword)) {
            return List.of();
        }
        int safeLimit = Math.max(1, Math.min(limit, 30));
        String path = "/search?keywords=" + encode(keyword) + "&limit=" + safeLimit + "&type=1" + cookieQuery();
        JsonNode root = getJson(path, "在线搜索");
        JsonNode songs = root.path("result").path("songs");
        if (!songs.isArray()) {
            songs = root.path("data").path("songs");
        }
        List<OnlineSong> result = new ArrayList<>();
        if (!songs.isArray()) {
            return result;
        }
        for (JsonNode node : songs) {
            String id = node.path("id").asText("");
            String title = node.path("name").asText("");
            if (id.isEmpty() || title.isEmpty()) {
                continue;
            }
            String artist = joinArtists(node);
            String album = pickAlbum(node);
            long duration = node.hasNonNull("dt") ? node.path("dt").asLong(0) : node.path("duration").asLong(0);
            result.add(new OnlineSong(id, name(), title, artist, album, duration));
            if (result.size() >= safeLimit) {
                break;
            }
        }
        return result;
    }

    @Override
    public OnlineTrack resolve(OnlineSong song) {
        if (!isConfigured() || song == null || !StringUtils.hasText(song.id())) {
            return null;
        }
        String id = encode(song.id());
        String audioUrl = firstSongUrl(getJsonOrNull("/song/url/v1?id=" + id + "&level=standard" + cookieQuery()));
        if (!StringUtils.hasText(audioUrl)) {
            audioUrl = firstSongUrl(getJsonOrNull("/song/url?id=" + id + cookieQuery()));
        }
        if (!StringUtils.hasText(audioUrl)) {
            return null;
        }
        String lyricText = null;
        JsonNode lyricRoot = getJsonOrNull("/lyric?id=" + id + cookieQuery());
        if (lyricRoot != null) {
            String text = lyricRoot.path("lrc").path("lyric").asText("");
            if (StringUtils.hasText(text)) {
                lyricText = text;
            }
        }
        return new OnlineTrack(audioUrl, lyricText);
    }

    private JsonNode getJsonOrNull(String path) {
        try {
            return getJson(path, "在线音乐");
        } catch (OperationFailedException e) {
            log.warn("在线音乐接口调用失败: {}", path, e);
            return null;
        }
    }

    private JsonNode getJson(String path, String action) {
        String baseUrl = musicProperties.getOnline().getBaseUrl();
        if (!StringUtils.hasText(baseUrl)) {
            throw new OperationFailedException(action + "失败：在线音乐源未配置");
        }
        String url = baseUrl.strip();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        long timeoutMs = Math.max(1000, musicProperties.getOnline().getTimeoutMs());
        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofMillis(timeoutMs))
                    .followRedirects(HttpClient.Redirect.NORMAL)
                    .build();
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url + path))
                    .GET()
                    .timeout(Duration.ofMillis(timeoutMs))
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "application/json, text/plain, */*");
            String cookie = musicProperties.getOnline().getCookie();
            if (StringUtils.hasText(cookie)) {
                builder.header("Cookie", cookie);
            }
            HttpResponse<String> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                throw new OperationFailedException(action + "失败：音乐服务返回状态码 " + response.statusCode());
            }
            return JsonUtil.readTree(response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OperationFailedException(action + "失败：请求被中断", e);
        } catch (OperationFailedException e) {
            throw e;
        } catch (Exception e) {
            log.warn("{}请求失败: {}", action, path, e);
            throw new OperationFailedException("在线音乐服务暂时不可用，请稍后再试", e);
        }
    }

    private String cookieQuery() {
        String cookie = musicProperties.getOnline().getCookie();
        return StringUtils.hasText(cookie) ? "&cookie=" + encode(cookie) : "";
    }

    private static String firstSongUrl(JsonNode root) {
        if (root == null) {
            return null;
        }
        JsonNode data = root.path("data");
        if (data.isArray() && !data.isEmpty()) {
            String url = data.get(0).path("url").asText("");
            return StringUtils.hasText(url) ? url : null;
        }
        String url = data.path("url").asText("");
        return StringUtils.hasText(url) ? url : null;
    }

    private static String joinArtists(JsonNode node) {
        JsonNode artists = node.path("ar");
        if (!artists.isArray()) {
            artists = node.path("artists");
        }
        if (!artists.isArray()) {
            return "";
        }
        List<String> names = new ArrayList<>();
        for (JsonNode artist : artists) {
            String artistName = artist.path("name").asText("");
            if (!artistName.isEmpty()) {
                names.add(artistName);
            }
        }
        return String.join("、", names);
    }

    private static String pickAlbum(JsonNode node) {
        String album = node.path("al").path("name").asText("");
        if (album.isEmpty()) {
            album = node.path("album").path("name").asText("");
        }
        return album;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
