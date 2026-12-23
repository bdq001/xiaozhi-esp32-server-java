package com.xiaozhi.music.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 听音乐能力的可调项（xiaozhi.music.*），server 与 dialogue 两个进程共用同一份默认值。
 */
@Configuration
@ConfigurationProperties(prefix = "xiaozhi.music")
@Data
public class MusicProperties {

    /** 全进程同时解码歌曲数上限 */
    private int maxConcurrentDecode = 2;

    /** 单首解码后 PCM 字节上限（16kHz/16bit/单声道约 32 字节每毫秒） */
    private long maxDecodedBytes = 40L * 1024 * 1024;

    /** 等确认话术 TTS 进入播放器的最长时间（毫秒），超时后直接播放音乐 */
    private long announceWaitMs = 2000;

    /** 单行歌词下发设备的字符上限 */
    private int lyricLineMaxChars = 80;

    /** list_music 返回给 LLM 的歌曲数上限 */
    private int listMaxSongs = 30;

    /** 当前歌曲自然播完后是否自动接下一首 */
    private boolean autoNext = true;

    /** 队列播完是否从头循环 */
    private boolean loop = false;

    /** 是否后台预解码下一首，缩短连播切歌静音 */
    private boolean preloadNext = true;

    /** 预解码 LRU 缓存保留的歌曲数 */
    private int decodeCacheSize = 2;

    private Online online = new Online();

    @Data
    public static class Online {
        /** 是否启用在线搜索下载；base-url 为空时即便启用也视为不可用 */
        private boolean enabled = false;

        /** 适配器类型，默认兼容 NeteaseCloudMusicApi 风格接口 */
        private String provider = "netease";

        /** 外部音乐 API 服务地址，例如 http://192.168.1.8:3000；留空即不启用 */
        private String baseUrl = "";

        /** 可选，部分接口需要登录态 */
        private String cookie = "";

        /** 单次搜索/取地址/歌词请求超时（毫秒） */
        private int timeoutMs = 15000;

        /** 下载单首歌的超时（毫秒） */
        private long downloadTimeoutMs = 120000;

        /** 语音点播在线解析总超时（毫秒） */
        private long resolveTimeoutMs = 45000;

        /** 单首下载大小上限 */
        private long maxSizeBytes = 50L * 1024 * 1024;

        /** 搜索条数 / 最多尝试候选数 */
        private int searchLimit = 5;
    }
}
