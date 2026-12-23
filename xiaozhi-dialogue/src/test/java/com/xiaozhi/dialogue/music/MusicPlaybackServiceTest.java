package com.xiaozhi.dialogue.music;

import com.xiaozhi.common.Speech;
import com.xiaozhi.common.model.music.LyricLine;
import com.xiaozhi.common.model.music.SongInfo;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.communication.common.SessionManager;
import com.xiaozhi.dialogue.event.AbortReason;
import com.xiaozhi.dialogue.event.ChatAbortedEvent;
import com.xiaozhi.dialogue.playback.PlaybackResult;
import com.xiaozhi.dialogue.playback.Player;
import com.xiaozhi.dialogue.runtime.Persona;
import com.xiaozhi.music.config.MusicProperties;
import com.xiaozhi.music.online.OnlineMusicService;
import com.xiaozhi.music.service.MusicLibraryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 音乐播放编排：确认话术等待、连续播放自动接歌、停止/打断保留队列、在线兜底、歌词切段边界 */
class MusicPlaybackServiceTest {

    private static final String SESSION_ID = "session-1";

    private SessionManager sessionManager;
    private MusicLibraryService library;
    private OnlineMusicService onlineMusicService;
    private MusicProperties props;
    private MusicPlaybackService service;
    private ChatSession session;
    private Player player;
    private Persona persona;
    private final Map<String, SongInfo> songs = new LinkedHashMap<>();
    private final List<CompletableFuture<PlaybackResult>> futures = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        sessionManager = mock(SessionManager.class);
        library = mock(MusicLibraryService.class);
        onlineMusicService = mock(OnlineMusicService.class);
        props = new MusicProperties();
        props.setPreloadNext(false);
        MusicDecodeCache decodeCache = new MusicDecodeCache(props);
        service = new MusicPlaybackService(sessionManager, library, onlineMusicService, props, decodeCache);

        session = mock(ChatSession.class);
        player = mock(Player.class);
        persona = mock(Persona.class);
        when(session.getSessionId()).thenReturn(SESSION_ID);
        when(session.isAudioChannelOpen()).thenReturn(true);
        when(session.getPlayer()).thenReturn(player);
        when(session.getPersona()).thenReturn(persona);
        when(sessionManager.getSession(SESSION_ID)).thenReturn(session);
        when(player.hasContent()).thenReturn(true);
        when(player.play(any(), nullable(com.xiaozhi.dialogue.playback.ReplyTag.class))).thenAnswer(invocation -> {
            CompletableFuture<PlaybackResult> future = new CompletableFuture<>();
            futures.add(future);
            return future;
        });

        SongInfo a = new SongInfo("a.mp3", "A歌", "甲", 100, 1L, false, true);
        SongInfo b = new SongInfo("b.mp3", "B歌", "乙", 100, 1L, false, true);
        songs.put(a.fileName(), a);
        songs.put(b.fileName(), b);
        when(library.defaultQueue()).thenReturn(List.of("a.mp3", "b.mp3"));
        when(library.findByFileName(anyString())).thenAnswer(invocation -> songs.get(invocation.getArgument(0, String.class)));
    }

    private static void awaitUntil(BooleanSupplier condition, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("等待条件超时");
    }

    @Test
    void afterAnnouncementWaitsUntilTtsContentArrives() throws Exception {
        when(player.hasContent()).thenReturn(false);
        service.requestPlay(session, songs.get("a.mp3"), true);

        Thread.sleep(120);
        verify(player, never()).play(any(), nullable(com.xiaozhi.dialogue.playback.ReplyTag.class));
        assertThat(service.isMusicPlaying(SESSION_ID)).isFalse();

        when(player.hasContent()).thenReturn(true);
        awaitUntil(() -> service.isMusicPlaying(SESSION_ID), 2000);
        verify(player, times(1)).play(any(), nullable(com.xiaozhi.dialogue.playback.ReplyTag.class));
    }

    @Test
    void completedSongAutoPlaysNextAndStopsAtQueueEnd() throws Exception {
        service.requestPlay(session, songs.get("a.mp3"), true);
        awaitUntil(() -> service.isMusicPlaying(SESSION_ID), 2000);
        assertThat(futures).hasSize(1);

        futures.get(0).complete(PlaybackResult.COMPLETED);
        assertThat(futures).hasSize(2);
        assertThat(service.isMusicPlaying(SESSION_ID)).isTrue();

        futures.get(1).complete(PlaybackResult.COMPLETED);
        assertThat(futures).hasSize(2);
        assertThat(service.isMusicPlaying(SESSION_ID)).isFalse();
    }

    @Test
    void loopWrapsToFirstSongAfterQueueEnd() throws Exception {
        props.setLoop(true);
        service.requestPlay(session, songs.get("a.mp3"), true);
        awaitUntil(() -> service.isMusicPlaying(SESSION_ID), 2000);

        futures.get(0).complete(PlaybackResult.COMPLETED);
        futures.get(1).complete(PlaybackResult.COMPLETED);

        assertThat(futures).hasSize(3);
        assertThat(service.isMusicPlaying(SESSION_ID)).isTrue();
    }

    @Test
    void stopAbortsPlaybackAndClearsQueue() throws Exception {
        service.requestPlay(session, songs.get("a.mp3"), true);
        awaitUntil(() -> service.isMusicPlaying(SESSION_ID), 2000);

        assertThat(service.stop(session)).isTrue();
        verify(player).abort();
        assertThat(service.isMusicPlaying(SESSION_ID)).isFalse();
        assertThat(service.stop(session)).isFalse();
    }

    @Test
    void abortedEventKeepsQueueForNextSongAndStopReportsStopped() throws Exception {
        service.requestPlay(session, songs.get("a.mp3"), true);
        awaitUntil(() -> service.isMusicPlaying(SESSION_ID), 2000);

        service.onChatAborted(new ChatAbortedEvent(this, SESSION_ID, "device-1", AbortReason.BARGE_IN));

        assertThat(service.isMusicPlaying(SESSION_ID)).isFalse();
        SongInfo next = service.nextSong(SESSION_ID);
        assertThat(next).isNotNull();
        assertThat(next.fileName()).isEqualTo("b.mp3");
        assertThat(service.stop(session)).isTrue();
        // 打断事件只清状态不再播放，整段测试期间只有最初那一次 play
        verify(player, times(1)).play(any(), nullable(com.xiaozhi.dialogue.playback.ReplyTag.class));
    }

    @Test
    void onlineSuccessDownloadsThenPlays() throws Exception {
        when(onlineMusicService.searchAndDownload("晴天")).thenReturn(songs.get("a.mp3"));

        service.requestOnlinePlay(session, "晴天");
        awaitUntil(() -> service.isMusicPlaying(SESSION_ID), 2000);

        verify(onlineMusicService).searchAndDownload("晴天");
        verify(player, times(1)).play(any(), nullable(com.xiaozhi.dialogue.playback.ReplyTag.class));
    }

    @Test
    void onlineFailureSpeaksMessageAndStaysIdle() throws Exception {
        when(onlineMusicService.searchAndDownload("不存在")).thenThrow(new IllegalArgumentException("网上没有找到《不存在》"));

        service.requestOnlinePlay(session, "不存在");
        awaitUntil(() -> {
            try {
                verify(persona).say("网上没有找到《不存在》");
                return true;
            } catch (AssertionError e) {
                return false;
            }
        }, 2000);

        assertThat(service.isMusicPlaying(SESSION_ID)).isFalse();
        verify(player, never()).play(any(), nullable(com.xiaozhi.dialogue.playback.ReplyTag.class));
    }

    @Test
    void buildSpeechesSlicesLyricsWithinPcmBounds() {
        int oneSecond = 16000 * 2;
        byte[] pcm = new byte[oneSecond];
        SongInfo song = new SongInfo("a.mp3", "歌名", "歌手", pcm.length, 1L, true, false);
        List<LyricLine> lyrics = List.of(new LyricLine(500, "第一行"), new LyricLine(20000, "超出行尾"));

        List<Speech> speeches = service.buildSpeeches(song, pcm, lyrics);

        assertThat(speeches).isNotEmpty();
        assertThat(speeches.get(0).getText()).isEqualTo("歌名");
        assertThat(speeches.stream().map(Speech::getText)).contains("第一行");
        int totalBytes = speeches.stream().mapToInt(speech -> speech.getOutput().length).sum();
        assertThat(totalBytes).isEqualTo(pcm.length);
        assertThat(speeches.stream().filter(speech -> "第一行".equals(speech.getText())).count()).isEqualTo(1);
        assertThat(speeches.stream().map(Speech::getText)).doesNotContain("超出行尾");
    }

    @Test
    void buildSpeechesWithoutLyricsPutsTitleOnFirstChunk() {
        byte[] pcm = new byte[16000 * 2 * 150 / 1000]; // 150ms，跨两块 60ms 帧
        SongInfo song = new SongInfo("a.mp3", "歌名", "", pcm.length, 1L, false, false);

        List<Speech> speeches = service.buildSpeeches(song, pcm, List.of());

        assertThat(speeches).hasSize(3); // 60ms 帧 1920 字节：1920 + 1920 + 960
        assertThat(speeches.get(0).getText()).isEqualTo("歌名");
        assertThat(speeches.get(1).getText()).isEmpty();
        assertThat(speeches.get(2).getText()).isEmpty();
        int totalBytes = speeches.stream().mapToInt(speech -> speech.getOutput().length).sum();
        assertThat(totalBytes).isEqualTo(pcm.length);
    }
}
