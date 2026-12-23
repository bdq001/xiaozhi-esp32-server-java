package com.xiaozhi.dialogue.music;

import com.xiaozhi.common.model.music.SongInfo;

import java.util.ArrayList;
import java.util.List;

/**
 * 单个会话的音乐播放状态。所有读写都在 lock 内进行；status 声明 volatile 以便无锁读取“是否正在放歌”。
 */
final class MusicSessionState {

    enum Status {
        /** 没有音乐在放也没有在找 */
        IDLE,
        /** 在线搜索下载中 */
        RESOLVING,
        /** 已确定歌曲，等确认话术 TTS 进入播放器后开播 */
        PENDING,
        /** 音乐帧正在播放 */
        PLAYING
    }

    final Object lock = new Object();
    long generation;
    volatile Status status = Status.IDLE;
    List<String> queue = new ArrayList<>();
    int cursor = -1;
    SongInfo current;
    /** 本次 IDLE 是被打断停掉音乐造成的，stop_music 据此给出“已停止”而不是“没在放” */
    boolean interruptedMusic;
    /** 连续播放失败计数，成功播完一首清零 */
    int consecutiveFailures;
    /** 解码失败时写给用户看的原因 */
    String failureHint;
}
