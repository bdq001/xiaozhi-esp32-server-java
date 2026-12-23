package com.xiaozhi.dialogue.music;

import com.xiaozhi.common.Speech;
import com.xiaozhi.common.model.music.LyricLine;
import com.xiaozhi.common.model.music.SongInfo;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.communication.common.SessionManager;
import com.xiaozhi.dialogue.event.ChatAbortedEvent;
import com.xiaozhi.dialogue.event.ChatSessionClosedEvent;
import com.xiaozhi.dialogue.playback.PlaybackResult;
import com.xiaozhi.dialogue.playback.Player;
import com.xiaozhi.dialogue.runtime.Persona;
import com.xiaozhi.music.config.MusicProperties;
import com.xiaozhi.music.online.OnlineMusicService;
import com.xiaozhi.music.service.MusicLibraryService;
import com.xiaozhi.utils.AudioUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/**
 * 会话级音乐播放编排：状态机、确认话术先后顺序、在线兜底调度、连续播放自动接歌、预解码与并发限制。
 * <p>
 * 连续播放依赖 ScheduledPlayer 的既有行为：play() 返回的 future 在发送线程处理完最后一帧的
 * endOf 标记时完成（此时发送循环尚未退出、未下发 tts stop）。在这条回调里同步调用 player.play(下一首)，
 * 新流立即接管发送循环，中间只有 SENTENCE_GAP 的 240ms 静音，无 tts stop/start，设备保持 SPEAKING。
 * 因此 COMPLETED 回调整理在发送线程上同步处理；FAILED/STOPPED 回调可能发生在 Player 持锁的线程上，
 * 必须异步处理或直接忽略，避免与 Player 的锁顺序形成环。
 */
@Slf4j
@Service
public class MusicPlaybackService {

    private final SessionManager sessionManager;
    private final MusicLibraryService library;
    private final OnlineMusicService onlineMusicService;
    private final MusicProperties musicProperties;
    private final MusicDecodeCache decodeCache;
    private final Semaphore decodePermits;
    private final Map<String, MusicSessionState> states = new ConcurrentHashMap<>();

    public MusicPlaybackService(SessionManager sessionManager, MusicLibraryService library,
                                OnlineMusicService onlineMusicService, MusicProperties musicProperties,
                                MusicDecodeCache decodeCache) {
        this.sessionManager = sessionManager;
        this.library = library;
        this.onlineMusicService = onlineMusicService;
        this.musicProperties = musicProperties;
        this.decodeCache = decodeCache;
        this.decodePermits = new Semaphore(Math.max(1, musicProperties.getMaxConcurrentDecode()));
    }

    /** 当前是否真的有音乐帧在播放（回声判定与打断策略据此区分 TTS 回复与音乐） */
    public boolean isMusicPlaying(String sessionId) {
        MusicSessionState state = states.get(sessionId);
        return state != null && state.status == MusicSessionState.Status.PLAYING;
    }

    /**
     * 请求播放一首本地曲库歌曲。
     *
     * @param afterAnnouncement 是否需要等本轮确认话术的 TTS 流先进入播放器（工具返回 returnDirect 文本时为 true）
     */
    public void requestPlay(ChatSession session, SongInfo song, boolean afterAnnouncement) {
        if (session == null || song == null) {
            return;
        }
        String sessionId = session.getSessionId();
        MusicSessionState state = stateOf(sessionId);
        boolean abortCurrent;
        long gen;
        synchronized (state.lock) {
            state.generation++;
            gen = state.generation;
            abortCurrent = state.status == MusicSessionState.Status.PLAYING;
            state.current = song;
            ensureQueueLocked(state, song);
            state.status = MusicSessionState.Status.PENDING;
            state.interruptedMusic = false;
            state.consecutiveFailures = 0;
            state.failureHint = null;
        }
        if (abortCurrent) {
            Player player = session.getPlayer();
            if (player != null) {
                player.abort();
            }
        }
        Thread.startVirtualThread(() -> startPlay(sessionId, state, gen, song, afterAnnouncement));
    }

    /** 本地未命中时的在线兜底：后台搜索下载，完成后自动播放 */
    public void requestOnlinePlay(ChatSession session, String keyword) {
        if (session == null || !StringUtils.hasText(keyword)) {
            return;
        }
        String sessionId = session.getSessionId();
        MusicSessionState state = stateOf(sessionId);
        boolean abortCurrent;
        long gen;
        synchronized (state.lock) {
            state.generation++;
            gen = state.generation;
            abortCurrent = state.status == MusicSessionState.Status.PLAYING;
            state.status = MusicSessionState.Status.RESOLVING;
            state.current = null;
            state.interruptedMusic = false;
            state.failureHint = null;
        }
        if (abortCurrent) {
            Player player = session.getPlayer();
            if (player != null) {
                player.abort();
            }
        }
        Thread.startVirtualThread(() -> resolveOnline(sessionId, state, gen, keyword.trim()));
    }

    /** 显式“下一首”：按队列循环取下一首（尚未建立队列时取默认队列第一首）；空曲库返回 null */
    public SongInfo nextSong(String sessionId) {
        MusicSessionState state = stateOf(sessionId);
        synchronized (state.lock) {
            if (state.queue == null || state.queue.isEmpty()) {
                List<String> defaults = library.defaultQueue();
                if (defaults.isEmpty()) {
                    return null;
                }
                state.queue = new ArrayList<>(defaults);
                state.cursor = -1;
            }
            NextSelection next = pickNextLocked(state, true);
            return next != null ? next.song() : null;
        }
    }

    /**
     * 停止音乐并清空队列。
     *
     * @return 是否确实有音乐在放或刚被对话打断（stop_music 据此选择话术）
     */
    public boolean stop(ChatSession session) {
        if (session == null) {
            return false;
        }
        MusicSessionState state = states.get(session.getSessionId());
        if (state == null) {
            return false;
        }
        boolean hadPlayback;
        synchronized (state.lock) {
            hadPlayback = state.status != MusicSessionState.Status.IDLE || state.interruptedMusic;
            state.generation++;
            state.status = MusicSessionState.Status.IDLE;
            state.current = null;
            state.queue = new ArrayList<>();
            state.cursor = -1;
            state.consecutiveFailures = 0;
            state.interruptedMusic = false;
            state.failureHint = null;
        }
        if (hadPlayback) {
            Player player = session.getPlayer();
            if (player != null) {
                player.abort();
            }
        }
        return hadPlayback;
    }

    /** 对话被中止（插话、设备 abort、goodbye、文字输入）：停状态但保留队列，供“换一首/下一首”接着取 */
    @EventListener
    public void onChatAborted(ChatAbortedEvent event) {
        MusicSessionState state = states.get(event.getSessionId());
        if (state == null) {
            return;
        }
        boolean stoppedMusic;
        synchronized (state.lock) {
            if (state.status == MusicSessionState.Status.IDLE) {
                return;
            }
            stoppedMusic = state.status == MusicSessionState.Status.PLAYING;
            state.generation++;
            state.status = MusicSessionState.Status.IDLE;
            state.current = null;
            state.interruptedMusic = stoppedMusic;
            state.failureHint = null;
        }
        if (stoppedMusic) {
            log.info("对话中止，音乐播放停止 - SessionId: {}, 原因: {}", event.getSessionId(), event.getReason());
        }
    }

    @EventListener
    public void onChatSessionClosed(ChatSessionClosedEvent event) {
        MusicSessionState state = states.remove(event.getSessionId());
        if (state == null) {
            return;
        }
        synchronized (state.lock) {
            state.generation++;
            state.status = MusicSessionState.Status.IDLE;
            state.current = null;
            state.queue = new ArrayList<>();
            state.cursor = -1;
        }
    }

    // ==================== 内部实现 ====================

    private MusicSessionState stateOf(String sessionId) {
        return states.computeIfAbsent(sessionId, key -> new MusicSessionState());
    }

    private boolean isCurrent(MusicSessionState state, long gen) {
        synchronized (state.lock) {
            return state.generation == gen;
        }
    }

    private void resolveOnline(String sessionId, MusicSessionState state, long gen, String keyword) {
        SongInfo song;
        try {
            song = onlineMusicService.searchAndDownload(keyword);
        } catch (Exception e) {
            log.warn("在线搜索下载音乐失败 - SessionId: {}, 关键词: {}", sessionId, keyword, e);
            if (isCurrent(state, gen)) {
                String message = StringUtils.hasText(e.getMessage())
                        ? e.getMessage() : "网上也没有找到《" + keyword + "》";
                finishWithSay(sessionId, state, gen, message);
            }
            return;
        }
        if (!isCurrent(state, gen)) {
            return;
        }
        ChatSession session = sessionManager.getSession(sessionId);
        if (session == null || !session.isAudioChannelOpen()) {
            finishState(state, gen);
            return;
        }
        synchronized (state.lock) {
            if (state.generation != gen) {
                return;
            }
            state.current = song;
            ensureQueueLocked(state, song);
            state.status = MusicSessionState.Status.PENDING;
            state.consecutiveFailures = 0;
            state.failureHint = null;
        }
        startPlay(sessionId, state, gen, song, false);
    }

    private void startPlay(String sessionId, MusicSessionState state, long gen, SongInfo song, boolean afterAnnouncement) {
        try {
            ChatSession session = sessionManager.getSession(sessionId);
            if (session == null || !session.isAudioChannelOpen()) {
                return;
            }
            Player player = session.getPlayer();
            if (player == null) {
                finishWithSay(sessionId, state, gen, "抱歉，音乐播放器还没准备好");
                return;
            }
            if (afterAnnouncement) {
                long waitMs = Math.max(0, musicProperties.getAnnounceWaitMs());
                long deadline = System.nanoTime() + waitMs * 1_000_000L;
                while (System.nanoTime() < deadline) {
                    if (!isCurrent(state, gen) || !session.isAudioChannelOpen()) {
                        return;
                    }
                    if (player.hasContent()) {
                        break;
                    }
                    Thread.sleep(20);
                }
            }
            CompletableFuture<PlaybackResult> future;
            synchronized (state.lock) {
                if (state.generation != gen) {
                    return;
                }
                if (!session.isAudioChannelOpen()) {
                    state.status = MusicSessionState.Status.IDLE;
                    state.current = null;
                    return;
                }
                // 在状态锁内调用 play：确认话术流若仍在队列里，新流按 fluxQueue 先进先出排在它后面
                future = player.play(buildMusicFlux(sessionId, state, gen, song), null);
                state.status = MusicSessionState.Status.PLAYING;
                state.failureHint = null;
            }
            future.whenComplete((result, error) -> onFutureDone(sessionId, state, gen, song, result, error));
            if (musicProperties.isPreloadNext()) {
                Thread.startVirtualThread(() -> preloadNext(sessionId, state, gen));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            log.error("启动音乐播放失败 - SessionId: {}, 歌曲: {}", sessionId, song.fileName(), e);
            finishWithSay(sessionId, state, gen, "抱歉，这首歌播放失败了");
        }
    }

    private void onFutureDone(String sessionId, MusicSessionState state, long gen, SongInfo song,
                              PlaybackResult result, Throwable error) {
        if (error != null) {
            log.warn("音乐播放异常 - SessionId: {}, 歌曲: {}", sessionId, song.fileName(), error);
            Thread.startVirtualThread(() -> handleFailure(sessionId, state, gen));
            return;
        }
        if (result == PlaybackResult.COMPLETED) {
            handleCompleted(sessionId, state, gen);
        } else if (result == PlaybackResult.FAILED) {
            // FAILED 回调可能发生在 Player 持有 encodeLock 的线程上，不能同步拿状态锁
            Thread.startVirtualThread(() -> handleFailure(sessionId, state, gen));
        }
        // STOPPED：打断/停止，由 stop()/ChatAbortedEvent 收尾
    }

    /** 歌曲 A 自然播完：在发送线程回调里同步接下一首，保持发送循环不断、无 tts stop/start */
    private void handleCompleted(String sessionId, MusicSessionState state, long gen) {
        synchronized (state.lock) {
            if (state.generation != gen || state.status != MusicSessionState.Status.PLAYING) {
                return;
            }
            state.consecutiveFailures = 0;
            state.failureHint = null;
            if (!musicProperties.isAutoNext()) {
                state.status = MusicSessionState.Status.IDLE;
                state.current = null;
                return;
            }
            NextSelection next = pickNextLocked(state, musicProperties.isLoop());
            if (next == null) {
                state.status = MusicSessionState.Status.IDLE;
                state.current = null;
                return;
            }
            SongInfo nextSong = next.song();
            state.cursor = next.cursor();
            state.current = nextSong;
            ChatSession session = sessionManager.getSession(sessionId);
            Player player = session != null ? session.getPlayer() : null;
            if (session == null || player == null || !session.isAudioChannelOpen()) {
                state.status = MusicSessionState.Status.IDLE;
                state.current = null;
                return;
            }
            CompletableFuture<PlaybackResult> nextFuture = player.play(
                    buildMusicFlux(sessionId, state, gen, nextSong), null);
            nextFuture.whenComplete((result, error) -> onFutureDone(sessionId, state, gen, nextSong, result, error));
        }
        if (musicProperties.isPreloadNext()) {
            Thread.startVirtualThread(() -> preloadNext(sessionId, state, gen));
        }
    }

    /** 解码/启动失败：跳过到下一首，连续失败达到队列长度则提示原因并停下 */
    private void handleFailure(String sessionId, MusicSessionState state, long gen) {
        SongInfo nextSong = null;
        String hint = "抱歉，这首歌播放失败了";
        synchronized (state.lock) {
            if (state.generation != gen || state.status != MusicSessionState.Status.PLAYING) {
                return;
            }
            if (StringUtils.hasText(state.failureHint)) {
                hint = state.failureHint;
            }
            state.failureHint = null;
            state.consecutiveFailures++;
            boolean hasMore = state.queue != null && !state.queue.isEmpty()
                    && state.consecutiveFailures < state.queue.size();
            if (musicProperties.isAutoNext() && hasMore) {
                NextSelection next = pickNextLocked(state, musicProperties.isLoop());
                if (next != null) {
                    nextSong = next.song();
                    state.cursor = next.cursor();
                    state.current = nextSong;
                }
            }
            if (nextSong == null) {
                state.status = MusicSessionState.Status.IDLE;
                state.current = null;
            }
        }
        if (nextSong == null) {
            notifySay(sessionId, hint);
            return;
        }
        startPlay(sessionId, state, gen, nextSong, false);
    }

    private void preloadNext(String sessionId, MusicSessionState state, long gen) {
        if (!musicProperties.isPreloadNext()) {
            return;
        }
        NextSelection next;
        synchronized (state.lock) {
            if (state.generation != gen || state.status != MusicSessionState.Status.PLAYING) {
                return;
            }
            next = pickNextLocked(state, musicProperties.isLoop());
        }
        if (next == null) {
            return;
        }
        SongInfo song = next.song();
        Path path = library.songPath(song);
        if (path == null || decodeCache.get(song.fileName(), path) != null) {
            return;
        }
        if (!decodePermits.tryAcquire()) {
            return;
        }
        try {
            decodeAndCache(song, path);
        } catch (Exception e) {
            log.debug("预解码下一首失败: {}", song.fileName(), e);
        } finally {
            decodePermits.release();
        }
    }

    private Flux<Speech> buildMusicFlux(String sessionId, MusicSessionState state, long gen, SongInfo song) {
        return Flux.defer(() -> {
            Path path = library.songPath(song);
            if (path == null) {
                setFailureHint(state, gen, "找不到这首歌曲文件");
                throw new MusicPlaybackException("找不到这首歌曲文件");
            }
            List<Speech> cached = decodeCache.get(song.fileName(), path);
            if (cached != null) {
                return Flux.fromIterable(cached);
            }
            if (!decodePermits.tryAcquire()) {
                setFailureHint(state, gen, "现在同时在放的歌太多了，稍后再试吧");
                throw new MusicPlaybackException("并发解码已满");
            }
            try {
                return Flux.fromIterable(decodeAndCache(song, path));
            } catch (MusicPlaybackException e) {
                setFailureHint(state, gen, e.getMessage());
                throw e;
            } catch (Exception e) {
                setFailureHint(state, gen, "抱歉，这首歌播放失败了");
                log.warn("解码音乐失败 - SessionId: {}, 歌曲: {}", sessionId, song.fileName(), e);
                throw new MusicPlaybackException("这首歌播放失败了", e);
            } finally {
                decodePermits.release();
            }
        });
    }

    /** 调用方必须已持有解码许可（或来自缓存命中） */
    private List<Speech> decodeAndCache(SongInfo song, Path path) throws Exception {
        List<Speech> cached = decodeCache.get(song.fileName(), path);
        if (cached != null) {
            return cached;
        }
        byte[] pcm = AudioUtils.readAsPcm(path.toString());
        if (pcm == null || pcm.length == 0) {
            throw new MusicPlaybackException("音频数据为空");
        }
        if (pcm.length > musicProperties.getMaxDecodedBytes()) {
            throw new MusicPlaybackException("这首歌太长了，暂时放不了");
        }
        List<LyricLine> lyrics = library.readLyrics(song.fileName());
        List<Speech> speeches = buildSpeeches(song, pcm, lyrics);
        decodeCache.put(song.fileName(), path, speeches);
        return speeches;
    }

    /**
     * 把整首 PCM 变成 Speech 列表：第 1 块带文本（歌名或第一段歌词），后续块只带音频。
     * 有 LRC 时按歌词时间轴切段，每段首块带该行歌词；16kHz/16bit 单声道每毫秒固定 32 字节。
     */
    List<Speech> buildSpeeches(SongInfo song, byte[] pcm, List<LyricLine> lyrics) {
        int chunkSize = AudioUtils.pcmBytes(AudioUtils.OPUS_FRAME_DURATION_MS);
        String title = StringUtils.hasText(song.title()) ? song.title() : song.fileName();
        List<Speech> speeches = new ArrayList<>();
        if (pcm == null || pcm.length == 0) {
            return speeches;
        }
        if (lyrics == null || lyrics.isEmpty()) {
            appendSegment(speeches, pcm, 0, pcm.length, title, chunkSize);
            return speeches;
        }
        int bytesPerMs = AudioUtils.SAMPLE_RATE * 2 / 1000;
        int totalMs = pcm.length / bytesPerMs;
        long firstTime = lyrics.get(0).timeMs();
        if (firstTime > 0) {
            int introEndMs = (int) Math.min(totalMs, firstTime);
            appendSegment(speeches, pcm, 0, Math.min(pcm.length, introEndMs * bytesPerMs), title, chunkSize);
        }
        for (int i = 0; i < lyrics.size(); i++) {
            LyricLine line = lyrics.get(i);
            long startMs = Math.max(0, line.timeMs());
            long endMs = i + 1 < lyrics.size() ? lyrics.get(i + 1).timeMs() : totalMs;
            if (endMs <= startMs) {
                continue;
            }
            int startByte = (int) Math.min((long) pcm.length, startMs * bytesPerMs);
            int endByte = (int) Math.min((long) pcm.length, endMs * bytesPerMs);
            if (endByte <= startByte) {
                continue;
            }
            appendSegment(speeches, pcm, startByte, endByte, line.text(), chunkSize);
        }
        if (speeches.isEmpty()) {
            appendSegment(speeches, pcm, 0, pcm.length, title, chunkSize);
        }
        return speeches;
    }

    private static void appendSegment(List<Speech> out, byte[] pcm, int startByte, int endByte, String text, int chunkSize) {
        if (startByte < 0 || endByte <= startByte || startByte >= pcm.length) {
            return;
        }
        boolean first = true;
        int safeEnd = Math.min(endByte, pcm.length);
        for (int pos = startByte; pos < safeEnd; pos += chunkSize) {
            int end = Math.min(pos + chunkSize, safeEnd);
            byte[] chunk = Arrays.copyOfRange(pcm, pos, end);
            if (first && StringUtils.hasText(text)) {
                out.add(new Speech(chunk, text));
            } else {
                out.add(new Speech(chunk));
            }
            first = false;
        }
    }

    private void ensureQueueLocked(MusicSessionState state, SongInfo song) {
        if (state.queue != null) {
            int idx = state.queue.indexOf(song.fileName());
            if (idx >= 0) {
                state.cursor = idx;
                return;
            }
        }
        List<String> defaults = library.defaultQueue();
        int idx = defaults.indexOf(song.fileName());
        if (idx >= 0) {
            state.queue = new ArrayList<>(defaults);
            state.cursor = idx;
            return;
        }
        List<String> all = new ArrayList<>(library.listSongs().stream().map(SongInfo::fileName).toList());
        if (!all.contains(song.fileName())) {
            all.add(song.fileName());
        }
        state.queue = all;
        state.cursor = all.indexOf(song.fileName());
    }

    private NextSelection pickNextLocked(MusicSessionState state, boolean wrap) {
        List<String> queue = state.queue;
        if (queue == null || queue.isEmpty()) {
            return null;
        }
        int size = queue.size();
        int cursor = Math.max(state.cursor, -1);
        for (int step = 1; step <= size; step++) {
            int idx = cursor + step;
            if (idx >= size) {
                if (!wrap) {
                    break;
                }
                idx = idx % size;
            }
            SongInfo song = library.findByFileName(queue.get(idx));
            if (song != null) {
                return new NextSelection(idx, song);
            }
        }
        return null;
    }

    private void setFailureHint(MusicSessionState state, long gen, String hint) {
        synchronized (state.lock) {
            if (state.generation == gen) {
                state.failureHint = hint;
            }
        }
    }

    private void finishState(MusicSessionState state, long gen) {
        synchronized (state.lock) {
            if (state.generation == gen) {
                state.status = MusicSessionState.Status.IDLE;
                state.current = null;
            }
        }
    }

    private void finishWithSay(String sessionId, MusicSessionState state, long gen, String text) {
        boolean current;
        synchronized (state.lock) {
            current = state.generation == gen;
            if (current && state.status != MusicSessionState.Status.IDLE) {
                state.status = MusicSessionState.Status.IDLE;
                state.current = null;
                state.failureHint = null;
            }
        }
        if (current) {
            notifySay(sessionId, text);
        }
    }

    private void notifySay(String sessionId, String text) {
        if (!StringUtils.hasText(text)) {
            return;
        }
        ChatSession session = sessionManager.getSession(sessionId);
        if (session == null || !session.isAudioChannelOpen()) {
            return;
        }
        Persona persona = session.getPersona();
        if (persona != null) {
            persona.say(text);
        }
    }

    private record NextSelection(int cursor, SongInfo song) {
    }
}
