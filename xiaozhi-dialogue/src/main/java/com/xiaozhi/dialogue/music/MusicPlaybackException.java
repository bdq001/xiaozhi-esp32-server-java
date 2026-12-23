package com.xiaozhi.dialogue.music;

/** 音乐解码/播放失败；message 直接作为给用户看的提示 */
class MusicPlaybackException extends RuntimeException {

    MusicPlaybackException(String message) {
        super(message);
    }

    MusicPlaybackException(String message, Throwable cause) {
        super(message, cause);
    }
}
