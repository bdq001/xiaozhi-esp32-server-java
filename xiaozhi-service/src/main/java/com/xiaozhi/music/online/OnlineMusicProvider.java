package com.xiaozhi.music.online;

import com.xiaozhi.common.model.music.OnlineSong;
import com.xiaozhi.common.model.music.OnlineTrack;

import java.util.List;

/**
 * 在线音乐源 SPI：搜索关键词，解析出音频下载地址与可选歌词。
 * 实现类需自行处理外部服务的字段兼容与超时降级。
 */
public interface OnlineMusicProvider {

    /** 适配器名，对应 xiaozhi.music.online.provider */
    String name();

    /** 是否已配置可用（地址非空且总开关打开） */
    boolean isConfigured();

    List<OnlineSong> search(String keyword, int limit);

    /** 解析音频下载地址与歌词；找不到可播放地址时返回 null */
    OnlineTrack resolve(OnlineSong song);
}
