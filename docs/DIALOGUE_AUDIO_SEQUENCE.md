# ESP32 语音对话链路时序图（xiaozhi-dialogue）

> 代码位置：`xiaozhi-dialogue`（端口 8092，设备 WebSocket 路径 `/ws/xiaozhi/v1/`）。`xiaozhi-server`（8091）只负责 OTA 与管理 API，不参与语音对话。
>
> 为避免单张图过宽、字号过小，按阶段拆成 7 张图：总览 → ① 上行音频与 VAD → ② 流式识别 → ③ 大模型对话 → ④ 分句 TTS 合成 → ⑤ Opus 下发 → ⑥ 插话打断。

## 总览

```mermaid
%%{init: {"sequence": {"useMaxWidth": false, "actorFontSize": 16, "messageFontSize": 16, "noteFontSize": 15, "actorMargin": 40, "messageMargin": 35}}}%%
sequenceDiagram
    autonumber
    participant ESP as ESP32
    participant DS as DialogueService
    participant STT as SttService
    participant P as Persona
    participant SY as Synthesizer
    participant PL as ScheduledPlayer

    ESP->>DS: ① Opus 音频帧（WebSocket 二进制）
    DS->>DS: VadService 断句 + AecService 去回声
    DS->>STT: ② stream(audioSinks) 流式识别
    STT-->>DS: SttResult（文本 + 情绪）
    DS->>P: ③ chat(userMessage)
    P->>SY: synthesize(speechFlux, tag)
    loop LLM 流式 token → 按标点分句
        P-->>SY: Flux<String> 句子文本
        SY->>SY: TtsService 合成 → PCM
        SY->>PL: ④ play(Flux<Speech>)
    end
    PL-->>ESP: ⑤ tts start / emotion / sentence_start 报文
    loop 每 60ms 一帧
        PL-->>ESP: Opus 二进制帧
    end
    PL-->>ESP: ⑥ tts stop（播完）
    Note over DS,PL: 播放中用户开口 → STT 中间文本 → Player.pause<br/>终稿裁决是真打断还是回声（见「插话打断」）
```

## ① 上行音频与 VAD 断句

```mermaid
%%{init: {"sequence": {"useMaxWidth": false, "actorFontSize": 16, "messageFontSize": 16, "noteFontSize": 15, "actorMargin": 40, "messageMargin": 35}}}%%
sequenceDiagram
    autonumber
    participant ESP as ESP32
    participant WSH as WebSocketHandler
    participant MH as MessageHandler
    participant DS as DialogueService
    participant VAD as VadService
    participant AEC as AecService
    participant CS as ChatSession<br/>(WebSocketChatSession)

    Note over ESP,CS: 前提：已建连并完成 hello / listen start，VadService.initSession() 已初始化

    ESP->>WSH: 二进制帧（Opus + timestamp）
    WSH->>WSH: BinaryProtocolCodec.decode(version, data)
    WSH->>MH: handleBinaryMessage(sessionId, opus, timestamp)
    MH->>DS: processAudioData(session, opus, timestamp)
    DS->>VAD: processAudio(sessionId, opus, echoTimestamp)
    VAD->>VAD: OpusProcessor.opusToPcm() 解码
    VAD->>AEC: process(sessionId, pcm, echoTimestamp)
    AEC-->>VAD: 去回声后的 PCM
    VAD->>VAD: SileroVadModel.infer() + 能量检测

    alt SPEECH_START（检测到开口）
        VAD-->>DS: VadResult(SPEECH_START, pcm)
        DS->>CS: closeAudioStream() + createAudioStream()
        DS->>DS: new SpeechTurn().newSegment(audioSinks)<br/>runSegment() 启动识别虚拟线程
    else SPEECH_CONTINUE（说话中）
        VAD-->>DS: VadResult(SPEECH_CONTINUE, pcm)
        DS->>CS: sendAudioData(pcm) → audioSinks.tryEmitNext()
    else SPEECH_ROTATE（单段到时长上限）
        VAD-->>DS: VadResult(SPEECH_ROTATE, pcm, segmentPcm)
        DS->>CS: closeAudioStream() + createAudioStream()<br/>SpeechTurn 新建段继续识别
    else SPEECH_END（静音超阈值）
        VAD-->>DS: VadResult(SPEECH_END, pcm)
        DS->>CS: completeAudioStream() 发结束信号
        DS->>CS: transitionIf(LISTENING → THINKING)
    end
```

## ② 流式语音识别（STT）

```mermaid
%%{init: {"sequence": {"useMaxWidth": false, "actorFontSize": 16, "messageFontSize": 16, "noteFontSize": 15, "actorMargin": 40, "messageMargin": 35}}}%%
sequenceDiagram
    autonumber
    participant DS as DialogueService
    participant STT as SttService<br/>(SenseVoiceSttService)
    participant CS as ChatSession
    participant ST as SpeechTurn
    participant PL as Player
    participant MS as MessageSender
    participant ESP as ESP32

    DS->>STT: stream(audioSinks.asFlux().publishOn(boundedElastic), onPartialText, hotwords)
    STT->>CS: 订阅 audioSinks，持续收 PCM 帧
    STT-->>DS: onPartialText(text) 中间结果
    DS->>PL: pause(5000ms) 疑似插话，等终稿裁决
    CS-->>STT: 流 complete（收句信号）
    STT->>STT: 音频拼段 → SenseVoice ONNX 识别
    STT-->>DS: SttResult(text, emotion, score…)
    DS->>ST: turn.merge(segment, sttResult) 多段拼接
    DS->>PL: announceFinal → sendStt(text)
    PL->>MS: sendSttMessage(session, text)
    MS->>CS: sendTextMessage(JSON)
    CS-->>ESP: {"type":"stt","text":...}
    DS->>DS: handleText() → Persona.chat()（进入 ③）
```

## ③ 大模型对话（LLM）

```mermaid
%%{init: {"sequence": {"useMaxWidth": false, "actorFontSize": 16, "messageFontSize": 16, "noteFontSize": 15, "actorMargin": 40, "messageMargin": 35}}}%%
sequenceDiagram
    autonumber
    participant DS as DialogueService
    participant P as Persona
    participant CV as Conversation
    participant CM as ChatModel<br/>(Spring AI)
    participant SY as Synthesizer
    participant DL as DialogueListener

    DS->>P: chat(userMessage, true, epoch, speechTurn)
    P->>P: new Turn，DialogueContext.startTurn(turnId)
    P->>CV: add(userMessage)
    P->>P: player.resetSpokenSentences()
    P->>SY: synthesize(speechFlux, TurnReplyTag)
    Note right of SY: speechFlux = Flux.defer(chatStream)<br/>→ TextChatService.toChatTokens<br/>→ SpeechTokenFilter.apply<br/>订阅时才真正调用 LLM
    SY->>P: 订阅触发 chatStream(turn)
    P->>P: ToolsSessionHolder.getAllFunction() 取工具
    P->>CV: messages(ctx) 装配历史
    CV-->>P: List<Message>
    P->>CM: stream(Prompt + ToolCallingChatOptions)
    loop 流式 token
        CM-->>P: Flux<ChatResponse>
        P-->>SY: ChatToken 文本（经 SpeechTokenFilter）
    end
    CM-->>P: onComplete → MessageAggregator
    P->>P: completeTurn() → buildTurn / commitTurn
    P->>DL: onDialogueTurn(DialogueTurn) 落库
    P->>CV: add(assistantMessage + 工具链)
```

## ④ 分句 TTS 合成

```mermaid
%%{init: {"sequence": {"useMaxWidth": false, "actorFontSize": 16, "messageFontSize": 16, "noteFontSize": 15, "actorMargin": 40, "messageMargin": 35}}}%%
sequenceDiagram
    autonumber
    participant P as Persona
    participant SY as Synthesizer<br/>(FileSynthesizer)
    participant SH as SentenceHelper
    participant TTS as TtsService<br/>(SherpaOnnxTtsService)
    participant PL as ScheduledPlayer
    participant OP as OpusProcessor

    P-->>SY: speechFlux（LLM 文本 token 流）
    SY->>SH: convert(stringFlux) 按标点分句
    loop 每凑满一句
        SH-->>SY: SentenceResult(text, mood)
        SY->>PL: play(sentence(text, mood), tag)
        PL->>SY: 订阅 Flux<Speech>
        SY->>TTS: roleSentence → textToSpeech(text)<br/>（boundedElastic 线程）
        TTS-->>SY: wav 文件 Path
        SY->>SY: AudioUtils.readAsPcmChunks() → Flux<Speech>
        SY-->>PL: PCM 分块（Speech）
        PL->>OP: pcmToOpus(pcm, true)
        OP-->>PL: EncodedFrame 列表 → frameQueue
        Note right of SY: 角色音色首帧前失败 → 本轮切换 fallbackTts 兜底
    end
```

## ⑤ Opus 下发到 ESP32

```mermaid
%%{init: {"sequence": {"useMaxWidth": false, "actorFontSize": 16, "messageFontSize": 16, "noteFontSize": 15, "actorMargin": 40, "messageMargin": 35}}}%%
sequenceDiagram
    autonumber
    participant PL as ScheduledPlayer
    participant MS as MessageSender
    participant CS as ChatSession<br/>(WebSocketChatSession)
    participant BC as BinaryProtocolCodec
    participant ESP as ESP32

    Note over PL: 虚拟线程 sendFramesLoop()，按 60ms 绝对时间轴发帧
    PL->>MS: sendTtsMessage(session, null, "start")
    MS->>CS: sendTextMessage
    CS-->>ESP: {"type":"tts","state":"start"}
    PL->>MS: sendEmotion(mood)
    MS->>CS: sendTextMessage
    CS-->>ESP: {"type":"llm","emotion":...}
    PL->>MS: sendSentenceStart(text, reply)
    MS->>CS: sendTextMessage
    CS-->>ESP: {"type":"tts","state":"sentence_start","text":...}
    loop 每 60ms 一帧
        PL->>MS: sendBinaryMessage(session, opusFrame, timestamp)
        MS->>CS: sendBinaryMessage(opus, timestamp)
        CS->>BC: encode(protocolVersion, opus, timestamp)
        CS-->>ESP: WebSocket 二进制帧（Opus）
    end
    PL->>PL: 队列排空 → sendStop()
    PL->>MS: sendTtsMessage(session, null, "stop")
    MS->>CS: sendTextMessage
    CS-->>ESP: {"type":"tts","state":"stop"}
    MS->>MS: publish TtsPlaybackCompletedEvent<br/>→ VadService.onTtsPlaybackEnd()
    PL->>PL: onPlaybackStopped() → Turn Phase COMPLETED→CLOSED
    PL->>CS: transitionTo(LISTENING)
```

## ⑥ 插话打断（barge-in）

```mermaid
%%{init: {"sequence": {"useMaxWidth": false, "actorFontSize": 16, "messageFontSize": 16, "noteFontSize": 15, "actorMargin": 40, "messageMargin": 35}}}%%
sequenceDiagram
    autonumber
    participant ESP as ESP32
    participant DS as DialogueService
    participant STT as SttService
    participant PL as Player
    participant AC as AddresseeClassifier
    participant P as Persona
    participant SY as Synthesizer

    Note over ESP,PL: 前提：设备正在播放回复（状态 SPEAKING）
    ESP->>DS: 上行语音 → VAD SPEECH_START → SttService.stream()
    STT-->>DS: onPartialText 中间文本
    DS->>PL: pause(5000ms) 暂停下发
    STT-->>DS: 终稿 text
    DS->>DS: resolveBargeIn() 判定
    DS->>PL: recentlySpoke(text) 是否自己刚说过（回声）
    DS->>DS: isBackchannel / endsWithQuestion
    DS->>AC: judge(chatModel, messages, spokenSentences, text)
    AC-->>DS: Verdict
    alt 确认真打断
        DS->>P: markInterrupted()
        DS->>DS: abortDialogue(session, BARGE_IN)
        DS->>P: interrupt()
        P->>SY: cancel() 断开上游文本订阅
        P->>P: onInterrupted() 截断对话历史
        P->>PL: stop()
        DS->>PL: abort() → 下发 tts stop
    else 回声 / 附和 / 不是对设备说话
        DS->>PL: resume() 续播
    end
```

## 核心类职责速查

| 类 | 职责 |
|---|---|
| `WebSocketHandler` | 设备 WebSocket 入口（`/ws/xiaozhi/v1/`），二进制帧解码交给 `MessageHandler` |
| `MessageHandler` | 文本消息分发（hello/listen/abort/goodbye/MCP），二进制音频转给 `DialogueService` |
| `DialogueService` | 对话编排：VAD 结果处理、STT 线程调度、插话裁决、中止收尾 |
| `VadService` | Opus 解码 → AEC → Silero VAD / 能量检测，输出 `SPEECH_START/CONTINUE/ROTATE/END` |
| `AecService` | 服务端回声消除，用下行 TTS 参考帧对消设备拾回的自己的声音 |
| `ChatSession` / `WebSocketChatSession` | 会话状态机（IDLE/LISTENING/THINKING/SPEAKING）、`audioSinks` 音频流、文本/二进制下发 |
| `SpeechTurn` | 一次说话的生命周期：多段 STT 换流、拼接、打断标记、录音 PCM |
| `SttService`（`SenseVoiceSttService`） | 消费音频流，输出带情绪的识别文本 |
| `Persona` | 单个角色运行时主体：组装 Prompt、调 `ChatModel`、驱动 `Synthesizer`，处理打断与收尾 |
| `Synthesizer`（`FileSynthesizer`） | 按标点分句、调 `TtsService` 合成、失败切兜底音色，逐句交给 `Player` |
| `TtsService`（`SherpaOnnxTtsService`） | 文本 → wav 文件 |
| `ScheduledPlayer` | 把 PCM 转 Opus，按 60ms 绝对时间轴下发 start/emotion/sentence_start/音频帧/stop |
| `MessageSender` | 组装 JSON 报文和二进制帧，经 `ChatSession` 写回 WebSocket |

## 几个关键点

- **四条线程路径**：WS 读线程做 VAD；每个识别段起一个虚拟线程跑 `SttService.stream()`；TTS 合成和播放器订阅在 `boundedElastic`；`ScheduledPlayer.sendFramesLoop()` 是单独的虚拟线程，按 60ms 节拍发帧（前 3 帧预缓冲 −180ms，句间补静音）。
- **LLM 与 TTS 是流水线**：`Persona.chat()` 里 `synthesize()` 一订阅，LLM 吐第一句就立刻分句合成，不等整段回复生成完。
- **打断机制**：STT 一出中间文本就 `player.pause(5s)`，终稿出来后再判断是回声/附和（续播）还是真打断（中止合成、截断历史、停播）。
- **`tts stop` 触发收尾**：`MessageSender.sendTtsMessage("stop")` 会发 `TtsPlaybackCompletedEvent`（VAD/AEC 重置状态），同时回调 `Persona.onPlaybackStopped()` 结束本轮，设备状态回到 `LISTENING`。
