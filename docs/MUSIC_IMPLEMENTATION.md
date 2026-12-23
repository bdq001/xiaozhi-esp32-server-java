# 语音听音乐能力实现说明（MUSIC_IMPLEMENTATION）

> 实施日期：2026-12-22　适用版本：7.0.0（xiaozhi-common / xiaozhi-service / xiaozhi-ai / xiaozhi-dialogue / xiaozhi-server / web）
> 对应设计文档：[MUSIC_PLAYBACK_DESIGN.md](MUSIC_PLAYBACK_DESIGN.md)
> 状态：已实现、已部署到本机 WSL Docker 环境，并已用 ESP32 真机验证可以听歌。

## 1. 实现概览

| 能力              | 实现方式                                                                                                                           |
| --------------- | ------------------------------------------------------------------------------------------------------------------------------ |
| 本地曲库播放          | 曲库目录 `uploads/music`，支持 mp3 + 可选同名 `.lrc` 歌词；`MusicLibraryService` 扫描/匹配                                                       |
| 语音点歌            | LLM 工具 `play_music`（本地优先，未命中且在线源可用时自动在线下载兜底）                                                                                   |
| 在线搜索 + 下载本地（预留） | `OnlineMusicProvider` SPI + `NeteaseStyleMusicProvider` 适配器 + `OnlineMusicService`；默认 `enabled=false`、`base-url` 为空即关闭，不发起外部请求 |
| 连续播放            | 一首自然播完后在 `ScheduledPlayer` 发送线程回调里同步 `play(下一首)`，无 tts stop/start；`MusicDecodeCache` 预解码下一首；`auto-next=true`、`loop=false` 可配   |
| 打断/回声适配         | 音乐阶段 STT 中间文本不暂停；终稿走 `resolveBargeIn`（歌名/LRC 歌词做回声匹配）；`ChatAbortedEvent` 停状态保留队列                                               |
| Web 音乐管理        | 新页面 `/music`「音乐管理」：本地曲库（上传 mp3、上传/替换 `.lrc`、试听、删除、加入歌单）、播放列表排序保存、在线搜索下载                                                        |
| 持久化部署           | 构建产物放 WSL `/home/bdq/xiaozhi/deploy/`，由 `docker-compose.yml` 只读挂载进容器                                                           |

## 2. 文件改动清单

### 2.1 xiaozhi-common（新增数据模型与 DTO）

| 文件                                                | 说明                                                                         |
| ------------------------------------------------- | -------------------------------------------------------------------------- |
| `common/model/music/SongInfo.java`（新）             | 曲目：`fileName, title, artist, sizeBytes, modifiedAt, hasLyrics, inPlaylist` |
| `common/model/music/LyricLine.java`（新）            | LRC 一行：`timeMs, text`                                                      |
| `common/model/music/OnlineSong.java`（新）           | 在线搜索结果：`id, source, title, artist, album, durationMs`                      |
| `common/model/music/OnlineTrack.java`（新）          | 在线解析结果：`audioUrl, lyricText`                                               |
| `common/model/req/MusicPlaylistReq.java`（新）       | `{songs: string[]}`                                                        |
| `common/model/req/MusicOnlineDownloadReq.java`（新） | `{id, source, title, artist, album, durationMs, keyword}`                  |
| `common/model/resp/MusicLibraryResp.java`（新）      | `{songs, playlist, onlineEnabled}`                                         |
| `common/model/resp/MusicOnlineSearchResp.java`（新） | `{enabled, provider, items}`                                               |
| `resources/application-common.yml`（改）             | 新增 `xiaozhi.music` 配置段（见 2.7）                                              |

### 2.2 xiaozhi-service（曲库与在线服务）

| 文件                                               | 说明                                                                                                                                                                                                                       |
| ------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `music/config/MusicProperties.java`（新）           | `@ConfigurationProperties("xiaozhi.music")` 全部可调项（见 2.7）                                                                                                                                                                 |
| `music/service/MusicFileService.java`（重写）        | 支持 `.mp3` / `.lrc` / `playlist.txt` 上传校验；`saveLyric`、`delete`（联动删歌词与歌单行）、`readPlaylistLines` / `writePlaylist`、`normalizePlaylistName`、`lyricNameOf`、`resolveInMusicDir`、`isMp3`、`validateText`（UTF-8 严格解码、拒 NUL、≤256KB） |
| `music/service/MusicLibraryService.java`（新）      | 目录快照（2s TTL + 主动失效）、`listSongs/playlist/defaultQueue/findByFileName/songPath/search/savePlaylist/readLyrics/parseLyricText/normalizeText`                                                                                |
| `music/online/OnlineMusicProvider.java`（新）       | SPI：`name/isConfigured/search/resolve`                                                                                                                                                                                   |
| `music/online/NeteaseStyleMusicProvider.java`（新） | 兼容 NeteaseCloudMusicApi 风格 `/search`、`/song/url/v1`（失败回退 `/song/url`）、`/lyric`；JDK HttpClient，可带 `Cookie` 头/参数                                                                                                           |
| `music/online/OnlineMusicService.java`（新）        | 在线搜索、选候选、流式下载到临时文件、mp3 文件头校验、原子移动入库、保存歌词、缓存失效、并发去重锁                                                                                                                                                                      |

### 2.3 xiaozhi-dialogue（播放编排与工具）

| 文件                                                      | 说明                                                                                                                                             |
| ------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------- |
| `dialogue/music/MusicPlaybackService.java`（新）           | 会话级音乐状态机、确认话术等待、在线兜底调度、连续播放、预解码、并发限制、事件监听                                                                                                      |
| `dialogue/music/MusicSessionState.java`（新）              | 会话状态：`lock, generation, status(IDLE/RESOLVING/PENDING/PLAYING), queue, cursor, current, interruptedMusic, consecutiveFailures, failureHint`    |
| `dialogue/music/MusicDecodeCache.java`（新）               | 已解码 `List<Speech>` 的 LRU 缓存（默认 2 首），按文件 mtime/size 校验失效                                                                                        |
| `dialogue/music/MusicPlaybackException.java`（新）         | 解码/播放失败异常，message 作为给用户看的提示                                                                                                                    |
| `dialogue/llm/tool/function/PlayMusicFunction.java`（重写） | 工具 `play_music`，`returnDirect=true`                                                                                                            |
| `dialogue/llm/tool/function/ListMusicFunction.java`（新）  | 工具 `list_music`，`returnDirect=false`                                                                                                           |
| `dialogue/llm/tool/function/NextMusicFunction.java`（新）  | 工具 `next_music`，`returnDirect=true`                                                                                                            |
| `dialogue/llm/tool/function/StopMusicFunction.java`（新）  | 工具 `stop_music`，`returnDirect=true`                                                                                                            |
| `dialogue/llm/tool/function/LocalMusicPlayer.java`（删）   | 旧本地播放实现                                                                                                                                        |
| `dialogue/llm/tool/function/PlayListGetter.java`（删）     | 旧歌单查询                                                                                                                                          |
| `dialogue/llm/tool/media/MusicPlayer.java`（删）           | 旧外部 API 播放实现（接口已失效）                                                                                                                            |
| `dialogue/DialogueService.java`（改）                      | 注入 `MusicPlaybackService`；`onSttPartialText` 音乐阶段不暂停；`releaseDiscardedTurn` 改实例方法并在音乐播放中恢复 `SPEAKING`（均对 `musicPlaybackService == null` 做了空保护） |
| `DialogueApplication.java`（改）                           | `@ComponentScan` 增加 `com.xiaozhi.music`（dialogue 需要曲库/在线服务 Bean）                                                                               |

### 2.4 xiaozhi-server（管理接口与迁移）

| 文件                                                                    | 说明                                                         |
| --------------------------------------------------------------------- | ---------------------------------------------------------- |
| `music/MusicController.java`（重写）                                      | 曲库/歌词/删除/歌单/在线搜索下载/试听流接口（见第 4 节）                           |
| `resources/db/migration/V92__add_music_management_permissions.sql`（新） | 菜单 `system:music` + 6 个 API 权限 + 授予管理员角色（roleId=1），共 7 条授权 |
| `test/.../architecture/ComponentScanCoverageArchTest.java`（改）         | 从 dialogue “刻意不扫描”集合中移除 `com.xiaozhi.music`                |

### 2.5 测试（新增 23 个用例）

| 文件                                                                        | 用例                                                                          |
| ------------------------------------------------------------------------- | --------------------------------------------------------------------------- |
| `xiaozhi-service/.../music/service/MusicFileServiceTest.java`             | 4：保存 mp3/lrc/歌单；非法内容与目录穿越；歌词需歌曲存在且删除联动；歌单名规整                                |
| `xiaozhi-service/.../music/service/MusicLibraryServiceTest.java`          | 5：列表解析/歌单/歌词；搜索优先级与规范化；LRC 多标签解析与截断；保存歌单过滤；空曲库回退文件名排序                       |
| `xiaozhi-service/.../music/online/OnlineMusicServiceTest.java`            | 5：两种字段结构解析；下载入库+保存歌词+本地命中不再请求；候选无地址报错；非 mp3 拒绝且临时文件清理；未配置报错                 |
| `xiaozhi-dialogue/.../dialogue/music/MusicPlaybackServiceTest.java`       | 9：确认话术等待；播完自动接下一首与队列播完停止；loop 回绕；stop 中止并清队列；打断保留队列；在线成功/失败；歌词切片边界；无歌词首块带标题 |
| `xiaozhi-dialogue/.../communication/protocol/ProtocolTestHarness.java`（改） | 注入 `MusicPlaybackService` mock，供 22 个协议回归用例通过                               |

### 2.6 web

| 文件                                              | 说明                                                                                                                                                              |
| ----------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `src/views/MusicView.vue`（新）                    | 「音乐管理」页面，两个标签页（本地曲库 / 在线搜索），见第 5 节                                                                                                                              |
| `src/services/music.ts`（新）                      | 接口封装：`getMusicLibrary / uploadMusicFile / uploadMusicLyric / deleteMusic / saveMusicPlaylist / searchOnlineMusic / downloadOnlineMusic / fetchMusicAudio(blob)` |
| `src/types/music.ts`（新）                         | `SongInfo / MusicLibraryResp / OnlineSong / MusicOnlineSearchResp`                                                                                              |
| `src/services/api.ts`（改）                        | 新增 `music` 路径组（root/lyric/playlist/onlineSearch/onlineDownload/stream）                                                                                          |
| `src/router/routes.ts`、`src/router/index.ts`（改） | `ROUTES.MUSIC='/music'`，路由 `music`，`permission: 'system:music'`，图标 `AudioOutlined`                                                                              |
| `src/locales/zh-CN.ts`、`en-US.ts`（改）            | `router.title.music` 与 `music.*` 全部中英文文案                                                                                                                        |

### 2.7 配置（`application-common.yml` 的 `xiaozhi.music`）

```yaml
xiaozhi:
  music:
    max-concurrent-decode: ${XIAOZHI_MUSIC_MAX_CONCURRENT_DECODE:2}   # 全进程同时解码数
    max-decoded-bytes: ${XIAOZHI_MUSIC_MAX_DECODED_BYTES:41943040}    # 解码 PCM 上限 40MB
    announce-wait-ms: ${XIAOZHI_MUSIC_ANNOUNCE_WAIT_MS:2000}          # 等确认话术入队上限
    lyric-line-max-chars: 80
    list-max-songs: 30
    auto-next: true          # 一首播完自动接下一首
    loop: false              # 队列播完是否循环
    preload-next: true       # 是否后台预解码下一首
    decode-cache-size: 2     # 预解码 LRU 容量
    online:
      enabled: ${XIAOZHI_MUSIC_ONLINE_ENABLED:false}                  # 默认关闭
      provider: ${XIAOZHI_MUSIC_ONLINE_PROVIDER:netease}
      base-url: ${XIAOZHI_MUSIC_ONLINE_BASE_URL:}                     # 留空不可用
      cookie: ${XIAOZHI_MUSIC_ONLINE_COOKIE:}
      timeout-ms: 15000
      download-timeout-ms: 120000
      resolve-timeout-ms: 45000
      max-size-bytes: 52428800
      search-limit: 5
```

对应的 `MusicProperties` 字段同名（kebab-case ↔ camelCase 绑定）。

## 3. 核心实现说明

### 3.1 曲库 `MusicLibraryService`

- 目录：`RuntimePathConfig.resolveMusicDir()`（容器 `/app/uploads/music`），只扫一层普通文件、忽略 `.` 开头的隐藏/临时文件，只收 `.mp3`。
- 文件名解析：`歌手 - 歌名.mp3` 拆成 artist/title；`歌名.mp3` 的 artist 为空。
- 快照缓存：`Snapshot(loadedAt, songs, byName, playlist)`，2 秒 TTL；本进程 `invalidate()` 立即失效（跨进程上传最多延迟 2 秒可见）。
- 歌单：`playlist.txt` 通过 `MusicFileService.normalizePlaylistName` 规整（缺 `.mp3` 自动补），过滤目录中不存在的文件并去重；`defaultQueue()` 歌单非空用歌单顺序，否则按文件名排序的全部歌曲。
- 搜索：`normalizeText` 做 NFKC（全角转半角）、小写、只保留字母数字（含汉字）；`matchRank` 优先级：完全相等（title/file/artist+title）→ 前缀 → title 包含 → artist 包含 → file 包含；再按关键词占标题长度的比例降序、文件名升序，最多返回 5 首。
- LRC 解析：去 BOM；按行匹配 `\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?\]`，一行多个时间标签展开成多行；丢弃无时间标签行、元信息行（`[ti:]` 不匹配）和空文本行；文本截断到 `max(10, lyricLineMaxChars)`；按时间升序；最多 500 行。

### 3.2 在线搜索下载 `OnlineMusicService`（预留）

- 适配器约定（`NeteaseStyleMusicProvider`）：
  - 搜索 `GET {base}/search?keywords={kw}&limit={n}&type=1`，兼容 `result.songs` / `data.songs` 两种外层，兼容 `ar[].name / al.name / dt` 与 `artists[].name / album.name / duration` 两种字段结构；歌手多人用 `、` 连接。
  - 取地址 `GET {base}/song/url/v1?id={id}&level=standard`，空地址回退 `/song/url?id=`；`data[0].url` 为空视为无版权/需会员返回 null。
  - 歌词 `GET {base}/lyric?id={id}` 取 `lrc.lyric` 原文。
  - 配置了 cookie 时同时带 `Cookie` 请求头和 `cookie=` 查询参数。
- `searchAndDownload(keyword)`：
  1. `library.search(keyword)` 本地命中直接返回（不再请求外部）；
  2. 未配置在线源抛 `IllegalArgumentException("在线音乐源未配置...")`；
  3. 按 `normalizeText(keyword)` 加进程内锁，防并发重复下载；锁内再查一次本地；
  4. 搜索无结果抛 `IllegalArgumentException("网上没有找到《X》")`；
  5. 依次尝试候选（最多 `search-limit` 个）：`downloadCandidate` 失败（无地址/下载失败/非 mp3/超限）记录 `OperationFailedException` 并继续下一个，全部失败抛最后一个失败原因。
- `downloadCandidate`：文件名 `歌手 - 歌名.mp3`（`sanitize` 去非法字符 `\/:*?"<>|` 与控制字符、合并空白、去开头 `.`、基名限长 96 字符，空则“未知歌曲”）；同名文件已存在直接复用；下载写 `uploads/music/.downloading-<uuid>.part`，边读边校验 `max-size-bytes` 与 `download-timeout-ms` 截止时间；读前 3 字节用 `MusicFileService.isMp3` 判型；`ATOMIC_MOVE` 落盘；歌词非空且 ≤256KB 且无 NUL 时写同名 `.lrc`（已存在不覆盖）；失效曲库缓存后按文件名反查 `SongInfo` 返回；`finally` 清理临时文件。
- 错误语义：参数/未配置/搜不到用 `IllegalArgumentException`（HTTP 400 透传文案），下载/校验/超限等用 `OperationFailedException`（HTTP 500 带文案）。

### 3.3 播放编排 `MusicPlaybackService`

**状态机（每个 sessionId 一份 `MusicSessionState`，并发状态读 `volatile status`）**

```
IDLE ──requestPlay（本地命中/下一首）──▶ PENDING（等确认话术 TTS 入队）──▶ PLAYING ──COMPLETED──▶ 自动接下一首（仍 PLAYING）
  ├──requestOnlinePlay──▶ RESOLVING（搜索下载）──成功──▶ PENDING/PLAYING
  │                         └──失败──▶ persona.say(原因) ──▶ IDLE
  └──任何状态下新请求/打断/关闭：generation + 1，旧任务失效
```

**关键方法**

- `requestPlay(session, song, afterAnnouncement)`：`generation++`；若原状态 `PLAYING` 用 `player.abort()` 停旧歌；`current=song`、`ensureQueueLocked`、`status=PENDING`；起虚拟线程 `startPlay`。
- `startPlay`：`afterAnnouncement=true` 时轮询 `player.hasContent()`（间隔 20ms，上限 `announce-wait-ms`），确认话术的 TTS 流一进播放器（或超时）就在 `state.lock` 内调用 `player.play(buildMusicFlux(...), null)` 并置 `PLAYING`（TTS 流还在时新流进 `ScheduledPlayer.fluxQueue` 先进先出排队，保证话术先播）。
- `onFutureDone`（挂在 `player.play()` 返回的 `CompletableFuture<PlaybackResult>` 上）：
  - `COMPLETED`：**同步**调用 `handleCompleted`（此时运行在发送线程、无锁）；
  - `FAILED` / `error`：**另起虚拟线程**调用 `handleFailure`（FAILED 回调可能发生在 Player 持有 `encodeLock` 的线程里，不能同步抢状态锁，避免锁顺序反转）；
  - `STOPPED`：忽略（打断/停止由 `stop()` 或 `ChatAbortedEvent` 收尾）。
- `handleCompleted`（连续播放核心）：校验 `generation/status`，清零连续失败；`auto-next=false` 或无下一首 → `IDLE`；有下一首则在 `state.lock` 内同步 `player.play(下一首)` 并递归挂回调。因为此时旧流 `fluxDisposable` 已为空、发送线程还活着，新流直接排到 `SENTENCE_GAP_MARKER`（4 帧 240ms 静音）之后，发送循环不退出、**不下发 tts stop/start**，设备保持 SPEAKING；解码期间发送线程用静音帧维持 60ms 时间轴。队列播完时不干预播放器，由发送线程正常 `sendStop` → `tts stop` → 设备回 LISTENING。
- `handleFailure`：`consecutiveFailures++`；`auto-next` 且失败次数 < 队列长度时取下一首重试（同一 generation），否则状态回 `IDLE` 并 `persona.say(failureHint 或“抱歉，这首歌播放失败了”)`。失败原因（找不到文件/解码失败/并发已满/歌曲太长）通过 `state.failureHint` 传递。
- `requestOnlinePlay`：`generation++`、停旧歌、`status=RESOLVING`；虚拟线程 `onlineMusicService.searchAndDownload(keyword)`，成功后设置 `current/queue` 为 `PENDING` 并 `startPlay(...false)`（不再等确认话术）；失败 `finishWithSay(错误文案或“网上也没有找到《X》”)`；代次变了则丢弃结果（已下载文件保留在曲库）。
- `nextSong(sessionId)`：队列为空时用 `defaultQueue()`；用 `pickNextLocked(state, wrap=true)` 取下一首（跳过不存在的文件）；不直接改游标，工具随后 `requestPlay` 会按歌名在队列中的位置重设 `cursor`。
- `stop(session)`：`hadPlayback = status != IDLE || interruptedMusic`；清空全部状态（`generation++`、`IDLE`、`current=null`、队列清空、`cursor=-1`、计数清零）；`hadPlayback` 时 `player.abort()`；返回是否确有音乐在放或刚被对话打断。
- 事件监听：`ChatAbortedEvent` → 若非 `IDLE`，`generation++`、`IDLE`、`current=null`，`interruptedMusic = (原状态 == PLAYING)`，**保留队列与游标**（供“换一首/下一首”接着取）；`ChatSessionClosedEvent` → 移除整个会话状态。
- `isMusicPlaying(sessionId)`：仅 `status == PLAYING` 返回 true，供 `DialogueService` 判定。

**音频流构造**

- `buildMusicFlux`：`Flux.defer` 惰性执行（在 `ScheduledPlayer` 的 `boundedElastic` 订阅线程上跑）；`library.songPath(song)` 为空 → 提示“找不到这首歌曲文件”；先查 `MusicDecodeCache`；未命中则 `decodePermits.tryAcquire()`（失败提示“现在同时在放的歌太多了，稍后再试吧”），解码并缓存后 `finally` 释放许可。`MusicPlaybackException` 会写入 `failureHint`。
- `decodeAndCache`：`AudioUtils.readAsPcm(path)`（JLayer 解码、16kHz/16bit 单声道）→ 空/超 `maxDecodedBytes` 抛异常 → `library.readLyrics` → `buildSpeeches` → 入缓存。
- `buildSpeeches(song, pcm, lyrics)`：
  - 帧块大小 `AudioUtils.pcmBytes(60)` = **1920 字节**（60ms）；无歌词：首块 `Speech(chunk, title)`，后续块无文本；
  - 有歌词：每毫秒固定 `AudioUtils.SAMPLE_RATE * 2 / 1000 = 32` 字节；`totalMs = pcm.length / 32`；`[0, 首行时间)` 前奏段文本=歌名；第 i 行 `[ti, t(i+1) 或 totalMs)` 文本=歌词行；时间越界按 PCM 长度截断；空段跳过；`appendSegment` 把每段切成 1920 字节块，段首块带文本；全部为空时回退按全曲切块带歌名。
- `MusicDecodeCache`：`LinkedHashMap` accessOrder LRU，容量 `decodeCacheSize`（默认 2），key=fileName，entry 存 `modifiedAt/size/List<Speech>`，读取时比对文件属性，过期即剔除。
- `preloadNext`：歌曲开始播放后起虚拟线程预解码队列下一首（`pickNextLocked` + 缓存命中检查 + 信号量 `tryAcquire`），失败只记 debug 日志。

### 3.4 工具（`ToolsGlobalRegistry.GlobalFunction` + `@Component` 自动注册）

四个工具都是 `FunctionToolCallback` + `ToolCallStringResultConverter` + `XiaozhiToolMetadata`：

| 工具           | returnDirect | 入参 Schema                     | 行为与返回                                                                                                                                                                                                                             |
| ------------ | ------------ | ----------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `play_music` | true         | `{songName?: string}`（可为空/缺省） | 空：从 `defaultQueue()` 随机取一首，空曲库→“曲库还是空的，先让管理员上传几首歌吧”；非空：`library.search` 命中→`requestPlay(song, true)`→“好的，为你播放《title》”；未命中且 `onlineMusicService.isAvailable()`→`requestOnlinePlay`→“本地没有《X》，我上网帮你找一下”；否则“曲库里没有找到《X》哦”。关键词截断 50 字符。 |
| `list_music` | false        | `{}`                          | “本地曲库共 N 首歌：歌名（歌手）、…”，受 `listMaxSongs` 与 800 字符双上限；空曲库→“曲库里还没有歌曲”。                                                                                                                                                                |
| `next_music` | true         | `{}`                          | `musicPlaybackService.nextSong(sessionId)`，空→“曲库里还没有可以播放的歌曲”；否则 `requestPlay(next, true)`→“下一首，《title》”。                                                                                                                          |
| `stop_music` | true         | `{}`                          | `musicPlaybackService.stop(session)` → “好的，音乐已停止” / “现在没有在播放音乐”。                                                                                                                                                                  |

工具返回文本会被 TTS 直接播报（`returnDirect=true`），所以文案是口语化短句。工具执行走 `XiaoZhiToolCallingManager`（并发上限 128、单次超时 120 秒）；工具内不阻塞等待播放。

### 3.5 `DialogueService` 适配

- 新增 `@Resource private MusicPlaybackService musicPlaybackService;`。
- `onSttPartialText`：开头增加 `if (musicPlaybackService != null && musicPlaybackService.isMusicPlaying(sessionId)) { bargeIn.set(true); return; }` —— 音乐阶段不因中间文本 `pause(5s)`，终稿再裁决。
- `releaseDiscardedTurn` 改为实例方法；回 `IDLE` 后若 `isMusicPlaying && player.hasContent()` 再 `transitionTo(SPEAKING)`，避免音乐播放中被误判状态/触发空闲超时。空认识别、回声丢弃、失败丢弃都会经过这里。

### 3.6 时序图

**点播（本地命中 / 在线兜底）**

```mermaid
%%{init: {"sequence": {"useMaxWidth": false, "actorFontSize": 15, "messageFontSize": 15, "noteFontSize": 14, "actorMargin": 36, "messageMargin": 30}}}%%
sequenceDiagram
    autonumber
    participant ESP as ESP32
    participant DS as DialogueService
    participant P as Persona / ChatModel
    participant T as PlayMusicFunction
    participant MS as MusicPlaybackService
    participant ON as OnlineMusicService
    participant PL as ScheduledPlayer

    ESP->>DS: “放首晴天”（listen/start + Opus 帧）
    DS->>DS: VAD → STT → handleText()
    DS->>P: chat(userMessage)
    P->>T: LLM tool_call play_music(songName="晴天")
    T->>T: MusicLibraryService.search("晴天")
    alt 本地命中
        T->>MS: requestPlay(session, song, true)
        T-->>P: returnDirect “好的，为你播放《晴天》”
    else 本地未命中且在线可用
        T->>MS: requestOnlinePlay(session, "晴天")
        T-->>P: returnDirect “本地没有《晴天》，我上网帮你找一下”
        MS->>ON: searchAndDownload("晴天")（虚拟线程）
        ON-->>MS: SongInfo（已下载入库）
        MS->>PL: startPlay(afterAnnouncement=false)
    end
    P->>PL: TTS 确认话术（tag=TurnReplyTag）
    MS->>PL: 等 hasContent 后 player.play(音乐流, null)
    PL-->>ESP: sentence_start(歌名/歌词) + 每 60ms Opus 帧
```

**连续播放（自动接歌）**

```mermaid
%%{init: {"sequence": {"useMaxWidth": false, "actorFontSize": 15, "messageFontSize": 15, "noteFontSize": 14, "actorMargin": 36, "messageMargin": 30}}}%%
sequenceDiagram
    autonumber
    participant PL as ScheduledPlayer(发送线程)
    participant MS as MusicPlaybackService
    participant DC as MusicDecodeCache
    participant ESP as ESP32

    PL->>PL: 歌曲 A 最后一帧处理 Frame.endOf → future 完成 COMPLETED
    PL-->>MS: whenComplete 同步回调 handleCompleted()
    MS->>MS: 校验 generation/status → pickNextLocked 取 B → 更新 cursor/current
    MS->>PL: 在 state.lock 内同步 player.play(Flux<B>, null)
    PL->>PL: B 帧排在 SENTENCE_GAP（4 帧 240ms 静音）后
    PL-->>ESP: 继续发 B 的 sentence_start + Opus 帧（无 tts stop/start）
    MS->>DC: 起虚拟线程预解码下一首（LRU，受信号量限制）
    Note over PL: 队列播完时不接歌：发送线程正常 sendStop → tts stop → 设备回 LISTENING
```

## 4. 管理端接口（`MusicController`，前缀 `/api/file`）

| 方法     | 路径                                       | 权限                                 | 审计     | 说明                                                                              |
| ------ | ---------------------------------------- | ---------------------------------- | ------ | ------------------------------------------------------------------------------- |
| GET    | `/api/file/music`                        | `system:music:api:list`            | —      | 返回 `{songs, playlist, onlineEnabled}`                                           |
| POST   | `/api/file/music`                        | `system:music:api:upload`          | 上传音乐   | multipart `file`，支持 mp3 / lrc / playlist.txt                                    |
| POST   | `/api/file/music/lyric?name=xxx.mp3`     | `system:music:api:upload`          | 上传歌词   | multipart `file`，保存为同名 `.lrc`；歌曲必须已存在                                           |
| DELETE | `/api/file/music?name=xxx.mp3`           | `system:music:api:delete`          | 删除音乐   | 同时删同名 `.lrc` 并从歌单移除；不存在抛 `IllegalArgumentException`                             |
| GET    | `/api/file/music/playlist`               | `system:music:api:list`            | —      | 歌单顺序文件名列表                                                                       |
| PUT    | `/api/file/music/playlist`               | `system:music:api:playlist`        | 保存歌单   | body `{songs:[...]}`，自动规整扩展名/去重/过滤不存在文件                                         |
| GET    | `/api/file/music/online/search?keyword=` | `system:music:api:online:search`   | —      | 返回 `{enabled, provider, items}`；未配置时 `enabled=false, items=[]`                  |
| POST   | `/api/file/music/online/download`        | `system:music:api:online:download` | 在线下载音乐 | body `MusicOnlineDownloadReq`：有 `id` 按指定结果下载，只有 `keyword` 走 `searchAndDownload` |
| GET    | `/api/file/music/stream?name=xxx.mp3`    | `system:music:api:list`            | —      | 试听：`ResponseEntity<Resource>` 返回 `audio/mpeg`，前端按 blob 拉取播放                     |

- 所有写接口都带 `@AuditLog`，满足 `SecurityAuditArchTest`；请求参数只用 `name` / `keyword`，不触发资源归属校验规则。
- 权限在 `V92__add_music_management_permissions.sql` 中插入并授予管理员角色；旧 `system:file:api:upload` 不再用于音乐接口。
- 部署后 Redis 中 `xiaozhi:system-global-tools` 已包含 `play_music / list_music / next_music / stop_music`，角色页「MCP Tools → 系统全局工具」可按角色勾选停用。

## 5. Web「音乐管理」页面

- 路由：`/music`（`ROUTES.MUSIC`），`meta.permission = 'system:music'`，图标 `AudioOutlined`，标题 `router.title.music`。
- **本地曲库** 标签页：
  - 工具栏：上传歌曲（`a-upload` 多选 `.mp3`，`before-upload` 拦截后走 `uploadMusicFile`，逐个提示成功/失败）、刷新、提示语；
  - 试听条：加载中状态、`<audio controls autoplay>` 播放 blob URL，`ended` 自动清理；
  - 表格列：歌名、歌手、大小（KB/MB）、歌词（有/无 tag）、歌单（根据本地 `playlist` 实时判断）、操作（试听、上传/替换歌词、加入歌单、删除带 `Modal.confirm`）；
  - 播放列表卡片：序号、歌名/歌手、上移/下移/移除；`playlistDirty` 时显示“有未保存的修改”，保存调 `PUT playlist` 并重载曲库；空歌单提示将按文件名顺序播放全部歌曲。
  - 删除正在试听的歌曲会先停止试听；页面卸载时 `URL.revokeObjectURL`。
- **在线搜索** 标签页：
  - `onlineEnabled`（来自曲库列表接口）为 false 时显示提示“在线音乐源未配置（xiaozhi.music.online.enabled / base-url）…”并禁用搜索框；
  - 搜索：`GET online/search`，展示歌名/歌手/专辑/时长；
  - 下载：`POST online/download`（超时放宽到 180 秒），下载中 loading、成功后按钮变“已加入曲库”并刷新本地曲库，失败由全局拦截器提示服务端文案。
- 兼容性验证：`vue-tsc --build` 通过，`vite build` 通过，vitest 全量 247 个用例通过。

## 6. 部署与运维

### 6.1 构建

```bash
# 后端（Windows，JDK 21 + Maven 3.9.16）
cd /d D:\source\esp32-service\xiaozhi-esp32-server-java
mvn -s scripts/maven-settings.xml -DskipTests -pl xiaozhi-server,xiaozhi-dialogue -am package
# 产物：xiaozhi-server/target/xiaozhi-server-7.0.0.jar
#       xiaozhi-dialogue/target/xiaozhi-dialogue-7.0.0-exec.jar

# 前端
cd web && npm ci && npm run type-check && npm run build-only   # 产物 web/dist
```

### 6.2 部署（持久化挂载）

WSL 部署目录 `/home/bdq/xiaozhi/deploy/`：

```
deploy/
├── xiaozhi-server.jar      ← xiaozhi-server-7.0.0.jar
├── xiaozhi-dialogue.jar    ← xiaozhi-dialogue-7.0.0-exec.jar
└── web/                    ← web/dist 内容
```

WSL `/home/bdq/xiaozhi/docker-compose.yml` 已添加只读挂载：

```yaml
volumes:
# server
  - /home/bdq/xiaozhi/deploy/xiaozhi-server.jar:/app/xiaozhi-server.jar:ro
# dialogue
  - /home/bdq/xiaozhi/deploy/xiaozhi-dialogue.jar:/app/xiaozhi-dialogue.jar:ro
# web
  - /home/bdq/xiaozhi/deploy/web:/usr/share/nginx/html:ro
```

- 共享环境变量（`x-app-environment`）新增透传：`XIAOZHI_MUSIC_ONLINE_ENABLED`（默认 `false`）、`XIAOZHI_MUSIC_ONLINE_BASE_URL`（默认空）、`XIAOZHI_MUSIC_ONLINE_COOKIE`、`XIAOZHI_MUSIC_MAX_CONCURRENT_DECODE`（默认 `2`）。
- 额外修正：web 健康检查由 `http://localhost:8084/` 改为 `http://127.0.0.1:8084/`（容器内 localhost 解析 IPv6 导致一直 unhealthy，非本次功能引入）。
- 更新流程：重新构建 → 覆盖 `deploy/` 中对应文件 → `cd /home/bdq/xiaozhi && docker compose up -d`（重建容器即可，挂载文件不丢）。
- 本次部署验证：5 个容器全部 `healthy`；server 日志 `Migrating schema xiaozhi to version "92 - add music management permissions"`、`Successfully applied 1 migration`；dialogue 正常启动；JDWP 端口 5005/5004 保留；`GET /api/file/music` 未登录返回 401（路由已注册），web `GET /music` 返回 200 且包含 `MusicView-*.js` 资源。

### 6.3 使用与启用在线源

- 使用：管理员登录 `http://localhost:8084` → 左侧「音乐管理」→ 上传 mp3（可配同名 `.lrc`）→ 对设备说“放首歌 / 播放《歌名》/ 下一首 / 停一下”。
- 启用在线搜索下载（当前预留未配置）：
  1. 准备一个兼容 NeteaseCloudMusicApi 风格的 HTTP 服务（需要 `/search`、`/song/url/v1`（或 `/song/url`）、`/lyric`）；
  2. 在 WSL `/home/bdq/xiaozhi/.env` 中添加：
     
     ```
     XIAOZHI_MUSIC_ONLINE_ENABLED=true
     XIAOZHI_MUSIC_ONLINE_BASE_URL=http://<服务地址>:<端口>
     XIAOZHI_MUSIC_ONLINE_COOKIE=<可选>
     ```
  3. `docker compose up -d server dialogue` 重建两个后端容器（挂载 jar 保留）；
  4. Web 音乐管理→在线搜索即可搜索并下载；设备点播本地没有的歌会自动走在线兜底。
  - 合规说明：在线源由部署者自行提供并对其使用负责，项目不内置任何未授权平台抓取逻辑。

### 6.4 排障关键字

- dialogue 日志：`在线搜索下载音乐失败`、`启动音乐播放失败`、`解码音乐失败`、`音乐播放异常`、`对话中止，音乐播放停止`、`预解码下一首失败`。
- 回调读取/确认话术失败时，检查 dialogue 启动是否包含 `com.xiaozhi.music` 扫描（日志 `Started DialogueApplication` 正常且工具调用不报 ClassNotFound/NoSuchBean）。
- 在线下载失败提示文案：`音乐下载失败，状态码`、`音乐下载失败，请检查网络后重试`、`下载音乐超时`、`歌曲文件超过大小限制`、`下载到的文件不是 mp3`、`没有找到《X》的可播放版本`。

## 7. 测试与验证记录

| 范围                                            | 结果                                                                                                                       |
| --------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------ |
| 后端全量 `mvn -s scripts/maven-settings.xml test` | 通过：common 46、service 194、ai 60、dialogue 173、server 222（2 skipped），共 695；BUILD SUCCESS                                    |
| 架构守卫                                          | `LogStyleTest`、`SecurityAuditArchTest`、`ComponentScanCoverageArchTest`、`ModuleBoundaryArchTest`、`MapperXmlArchTest` 全部通过 |
| 新增音乐单测                                        | 23 个：`MusicFileServiceTest` 4、`MusicLibraryServiceTest` 5、`OnlineMusicServiceTest` 5、`MusicPlaybackServiceTest` 9        |
| 前端                                            | `npm run type-check` 通过；`npm run build-only` 成功；`npm run test:run` 32 个文件 247 个用例全部通过                                    |
| 部署冒烟                                          | 容器健康、Flyway V92、Redis 工具清单、接口 401/200、web 资源加载均正常                                                                        |
| 真机                                            | 用户实测可以听歌（点播/播放流程正常）                                                                                                      |

## 8. 已知限制与后续可做

- 当前一次只播放单首或顺序连播队列，`loop` 默认 false；无“上一首”“暂停/继续”工具。
- mp3 解码为整首读入内存（`AudioUtils.readAsPcm`），靠 `max-concurrent-decode=2`、`max-decoded-bytes=40MB` 兜底；如需长音频可后续做流式分块解码或磁盘 Opus 缓存。
- 无 `.lrc` 的歌曲只带歌名做回声匹配，若设备本地 AEC 失效且歌声进入 STT 会落到 `AddresseeClassifier` 多一次模型判断；常放歌曲建议配 `.lrc`。
- 在线下载服务为同步执行（Web 端超时 180 秒），超大歌曲或慢源可能超时；在线源未配置时自动退回本地模式。
- 歌词逐行下发时每行会随 `ScheduledPlayer` 的既有逻辑发一条 emotion 报文，暂未做开关。
- WSL 的 `docker-compose.yml` 与 D 仓库版本已分叉（含 JDWP 端口、deploy 挂载、music 环境变量与 web 健康检查修正），只作用于本机部署；D 仓库 compose 保持上游干净。
