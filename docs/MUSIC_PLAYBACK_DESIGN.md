# 语音听音乐能力设计文档（本地曲库 + 在线搜索下载 + 连续播放 + Web 音乐管理）

> 适用版本：7.0.0（xiaozhi-dialogue + xiaozhi-server + web）
> 状态：已实施并部署（2026-12-22）。在线源代码与配置预留、默认关闭；Web 试听已实现；jar 与 web dist 已通过 compose 挂载持久化。

## 1. 目标与非目标

### 1.1 目标

用户对 ESP32 小智说“放首歌 / 播放晴天 / 有什么歌 / 下一首 / 停一下”，设备通过现有语音通道播放音乐：

- **本地曲库**：服务端 `uploads/music` 目录下的本地 mp3（管理端上传、在线下载入库）；
- **在线搜索 + 下载本地**：点播的歌本地没有时，自动在线搜索 → 下载到本地曲库 → 再从本地播放（下载即缓存，下次直接本地命中，离线也能放）；
- **连续播放**：当前歌曲播完后自动无缝接下一首（队列顺序播放，可配置循环），也支持语音“下一首 / 停一下”；
- **Web 音乐管理**：管理后台新增「音乐管理」页面——上传/删除歌曲、上传歌词、调整歌单顺序、在线搜索并一键下载入库；
- 复用现有音频下发通道（`tts` 报文 + 60ms Opus 二进制帧），设备端固件不改；支持多设备并发、独立打断；沿用现有打断、空闲超时、会话关闭清理。

### 1.2 非目标（本期不做）

- 边下边播的流式在线播放（统一“先下载入库、再走本地播放管线”）；
- 浏览器内完整播放器/歌词同步预览（页面只做曲库管理与在线下载；Web 试听为可选小功能，见待确认）；
- 设备本地存储播放、多房间同步、实时音量控制；
- 内置任何未授权的商业音乐平台接口（在线源通过可配置的外部音乐 API 接入，见 4.3 合规说明）。

## 2. 现状盘点（已有资产与问题）

### 2.1 可复用的已有设施

| 资产           | 位置                                                                                                              | 现状                                                                                                                                                          |
| ------------ | --------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------- |
| 音乐上传接口       | `POST /api/file/music`（`MusicController`）                                                                       | 已实现，权限 `system:file:api:upload`，审计日志；`MusicFileService.save` 按文件头校验 mp3、≤50MB，落盘到 `RuntimePathConfig.resolveMusicDir()` = `uploads/music`                   |
| 存储卷共享        | `docker-compose.yml`                                                                                            | `server` 和 `dialogue` 都挂载 `uploads_data:/app/uploads`，server 上传/下载的文件 dialogue 可直接读                                                                         |
| 播放通道         | `Player` / `ScheduledPlayer`                                                                                    | 通用 `play(Flux<Speech>, ReplyTag)`；内部 `fluxQueue` 先进先出排队；非回复帧（tag=null）不写回复录音，只喂 AEC 参考；`play()` 返回 `CompletableFuture<PlaybackResult>` 在最后一帧处理完时完成（发送线程上回调） |
| mp3 → PCM    | `AudioUtils.readAsPcmChunks`                                                                                    | JLayer 纯 Java 解码 mp3，下混单声道、重采样到 16kHz/16bit，切成 1920 字节（60ms）块，无 ffmpeg 依赖                                                                                   |
| 帧文本/歌词显示通道   | `ScheduledPlayer.sendSpeech`                                                                                    | 第 1 帧带 `Speech.text` 时下发 `tts sentence_start` 报文，再发音频帧                                                                                                      |
| 打断与回声        | `DialogueService.onSttPartialText` / `resolveBargeIn` / `abortDialogue`、`Player.recentlySpoke`                  | partial 到达时 `player.pause(5s)`；终稿后用“最近下发过的句子”做回声比对，再判附和/是否对设备说话；确认打断后 `abortDialogue(BARGE_IN)` → 合成器 cancel + 截断历史 + `player.abort()`（下发 tts stop）         |
| 事件           | `ChatAbortedEvent`、`ChatSessionClosedEvent`、`TtsPlaybackCompletedEvent`                                         | 中止/关闭会话时发布，可用于清理音乐状态                                                                                                                                        |
| 工具框架         | `ToolsGlobalRegistry.GlobalFunction` + `SystemToolRegistrar`                                                    | `@Component` 即自动注册为系统全局工具，角色可经 `McpToolExcludeService` 按角色/全局启停；`returnDirect=true` 的结果直接播报不再问 LLM                                                          |
| 权限/菜单机制      | Flyway 迁移（当前最新 V91）+ `sys_permission`/`sys_auth_role_permission`，前端 `web/src/router` + `AppSidebar` + `useMenu` | 新增权限菜单照 V5 的写法：插菜单+API 子权限并授予管理员角色（roleId=1）                                                                                                                |
| Web 构建部署     | `Dockerfile-web`（`npm run build-only` → nginx `/usr/share/nginx/html`）                                          | 本机有 Node 24/npm 11，可本地构建 `dist` 后 `docker cp` 进 `xiaozhi-web` 容器                                                                                            |
| 旧音乐代码（已注释停用） | `LocalMusicPlayer`、`PlayListGetter`、`PlayMusicFunction`、`MusicPlayer`                                           | 见 2.2，不直接放开                                                                                                                                                 |

### 2.2 旧实现为什么不能直接放开注释

1. **只做精确文件名匹配**（`songName + ".mp3"`），也不能在线兜底；
2. **60ms 延迟调度有竞态**：确认话术的 TTS 流如果晚于 60ms 才进入播放器队列，音乐会抢在确认话术前面播；
3. **没有会话级播放状态**：不支持停止、下一首、换歌、连续播放；被打断后状态不清；
4. **音乐阶段的打断/回声没处理**：STT 一有中间文本就 `pause(5s)`，音乐没有歌词文本可做回声匹配，容易误暂停、每句人声都去调 LLM 分类；
5. **资源无保护**：整首 mp3 一次解码进内存，多设备并发没有上限；
6. **上传能力不足**：不能传歌词，没有列表/删除/歌单接口；旧在线 API（`api.xiaozhi.com`）已失效。

### 2.3 设备实测能力（重要）

`xiaozhi-dialogue` 日志中设备 hello 报文：

```
HelloMessage(version=2, features=HelloFeatures(mcp=true, aec=false), audioParams=(1, opus, 16000, 60ms))
```

`aec=false` 表示设备没有要求服务端做回声消除；历史日志中 TTS 播放期间未出现 VAD 误触发（大概率有设备本地 AEC）。服务端兜底靠 `Player.recentlySpoke` 文本回声匹配（最近 10 秒下发过、正在播放 6 秒内的句子，≥3 字、0.8 相似度模糊子序列匹配）。音乐比 TTS 长得多，必须让“正在播放的内容文本”可被匹配，见 4.6。

## 3. 用户场景与指令

| 场景                   | LLM 调用                      | 效果                                     |
| -------------------- | --------------------------- | -------------------------------------- |
| “放首歌 / 随便放一首 / 来点音乐” | `play_music(songName="")`   | 队列第一首/随机一首播放，随后按队列自动连播，直至队列播完或“停一下”    |
| “播放晴天 / 放周杰伦的歌”（本地有） | `play_music(songName="晴天")` | 本地匹配，确认话术后播放                           |
| “播放 XX”（本地没有，在线源已配置） | `play_music(songName="XX")` | 播报“本地没有，上网找找”→ 后台搜索下载入库 → 自动播放，随后按队列连播 |
| “播放 XX”（本地没有，在线源未配置） | `play_music` 返回未找到          | 提示“曲库里没有找到《X》”                         |
| “有什么歌 / 歌单里有什么”      | `list_music()`              | 列出本地曲库（LLM 组织语言回答）                     |
| “下一首 / 换一首 / 上一首”?   | `next_music()`              | 切到队列下一首（循环）并继续连播                       |
| “停一下 / 别放了 / 关掉音乐”   | `stop_music()`              | 停止音乐与连播并回应                             |
| 播放中直接说别的话            | 打断流程 + 新需求                  | 先停音乐，再正常对话                             |
| 管理后台                 | 打开「音乐管理」                    | 上传/删除/歌词/歌单排序；在线搜索并下载入库                |

## 4. 总体设计

### 4.1 模块与改动清单

**xiaozhi-service（server 与 dialogue 共用）**

| 文件                                                                | 改动                                                                                                                                                                                     |
| ----------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `com/xiaozhi/music/service/MusicFileService.java`                 | 扩展：`.lrc` 上传校验（UTF-8 文本，≤256KB，拒 NUL）；`list()`、`delete(name)`（连同名 `.lrc` 一起删）、`readPlaylist()/savePlaylist()`；所有写操作保持 `baseName + normalize + startsWith(musicDir)` 目录穿越防护             |
| `com/xiaozhi/music/service/MusicLibraryService.java`（新增）          | 曲库扫描与查询：`listSongs()`、`search(keyword)`、`findByFileName(name)`、`defaultQueue()`（playlist.txt 非空用歌单，否则按文件名排序）、`readLyrics(fileName)`（解析 LRC）；目录快照带短 TTL 缓存（按文件 mtime 校验），上传/下载后主动失效     |
| `com/xiaozhi/music/model/SongInfo.java`（新增）                       | 曲目信息：`fileName`、`title`、`artist`（`歌手 - 歌名.mp3` 时拆出）、`sizeBytes`、`modifiedAt`、`hasLyrics`、`inPlaylist`                                                                                  |
| `com/xiaozhi/music/online/OnlineMusicProvider.java`（新增）           | 在线音乐源 SPI：`name()`、`isConfigured()`、`search(keyword, limit)` → `List<OnlineSong>`、`resolve(OnlineSong)` → `OnlineTrack`（音频地址 + 可选 LRC 文本）                                              |
| `com/xiaozhi/music/online/OnlineSong.java`、`OnlineTrack.java`（新增） | 数据对象：`OnlineSong(id, source, title, artist, album, durationMs)`；`OnlineTrack(audioUrl, lyricText, format)`                                                                             |
| `com/xiaozhi/music/online/NeteaseStyleMusicProvider.java`（新增）     | 默认适配器：对接自建/可配置的 NeteaseCloudMusicApi 风格 HTTP 服务（`/search`、`/song/url/v1`、`/lyric`），详见 4.3；带超时、限额、错误降级                                                                                  |
| `com/xiaozhi/music/online/OnlineMusicService.java`（新增）            | 在线搜索/下载编排：`search(keyword)`、`searchAndDownload(keyword)`（选最佳候选 → 下载到临时文件 → mp3 文件头校验 → 原子移动入库 → 保存 `.lrc` → 失效曲库缓存 → 返回 `SongInfo`）；同名歌曲下载去重（按归一化 key 加锁）；供 dialogue 工具与 server 管理接口共用 |
| `com/xiaozhi/music/config/MusicProperties.java`（新增）               | `@ConfigurationProperties("xiaozhi.music")` 配置绑定（见 4.8）                                                                                                                                |

**xiaozhi-server**

| 文件                                                           | 改动                                                                                                                                 |
| ------------------------------------------------------------ | ---------------------------------------------------------------------------------------------------------------------------------- |
| `com/xiaozhi/music/MusicController.java`                     | 保留并调整 `POST /api/file/music`（mp3 上传）；新增列表、歌词上传、删除、歌单读写、在线搜索、在线下载接口（见 4.9），写操作带 `@AuditLog`，改用新权限码 `system:music:api:*`             |
| `db/migration/V92__add_music_management_permissions.sql`（新增） | 插入「音乐管理」菜单 `system:music`（path `/music`，component `page/Music`）及 API 子权限，授予管理员角色（roleId=1），照 `V5__add_web_chat_permission.sql` 的写法 |
| `XiaozhiApplication.java`                                    | `@ConfigurationPropertiesScan`/包扫描确认包含 `com.xiaozhi.music`（已有 `com.xiaozhi.music` 扫描）                                              |

**xiaozhi-dialogue**

| 文件                                                                                                | 改动                                                                                                    |
| ------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------- |
| `dialogue/music/MusicPlaybackService.java`（新增）                                                    | 会话级音乐播放编排：状态表、待播/在线解析调度、取消、队列游标、连续播放自动接歌、预解码缓存、并发限制、监听 `ChatAbortedEvent`/`ChatSessionClosedEvent` 清理 |
| `dialogue/music/MusicSessionState.java`（新增）                                                       | 每会话：`queue`、`cursor`、`status`（IDLE / RESOLVING / PENDING / PLAYING）、`generation`、`current`            |
| `dialogue/music/MusicDecodeCache.java`（新增）                                                        | 已解码歌曲 LRU 缓存（默认 2 首）用于下一首预解码，缩短切歌静音；受并发解码信号量约束                                                        |
| `llm/tool/function/PlayMusicFunction.java`（重写）                                                    | 工具 `play_music`（替换旧在线版），`returnDirect=true`，本地优先 + 在线兜底                                               |
| `llm/tool/function/StopMusicFunction.java`（新增）                                                    | 工具 `stop_music`                                                                                       |
| `llm/tool/function/NextMusicFunction.java`（新增）                                                    | 工具 `next_music`                                                                                       |
| `llm/tool/function/ListMusicFunction.java`（新增）                                                    | 工具 `list_music`，`returnDirect=false`                                                                  |
| `llm/tool/function/LocalMusicPlayer.java`、`PlayListGetter.java`、`llm/tool/media/MusicPlayer.java` | 删除（被替代）                                                                                               |
| `DialogueService.java`                                                                            | 小改：① `onSttPartialText` 在音乐播放中不暂停（只标记疑似打断）；② 音乐播放中回声被丢弃后把状态恢复为 `SPEAKING`                             |
| `Player` / `ScheduledPlayer`                                                                      | **不改**（连续播放依赖其 `play()` 在流完成回调里重新入队的既有行为，见 4.5 验证点）                                                   |
| `PlayHuiBenFunction` / `HuiBenPlayer`                                                             | 保持停用不动（绘本不在范围）                                                                                        |

**web**

| 文件                                                   | 改动                                                                              |
| ---------------------------------------------------- | ------------------------------------------------------------------------------- |
| `src/views/MusicView.vue`（新增）                        | 「音乐管理」页面（本地曲库 + 在线搜索两个标签页），见 4.9                                                |
| `src/services/music.ts`、`src/services/api.ts`（新增/修改） | 音乐管理接口封装                                                                        |
| `src/router/routes.ts`、`src/router/index.ts`         | 新增 `ROUTES.MUSIC = '/music'` 与路由项（`permission: 'system:music'`，菜单图标、i18n title） |
| `src/locales/zh-CN.ts`、`en-US.ts`                    | 新增菜单与页面文案                                                                       |
| `src/utils/menuIcons.ts`（如需要）                        | 菜单图标映射                                                                          |

### 4.2 曲库约定

- 目录：`${data-dir}/uploads/music/`（当前容器 `/app/uploads/music`），只扫描该目录一级文件，不递归子目录、忽略 `.` 开头临时文件。
- `*.mp3`：必需，沿用 50MB 上限与文件头校验。文件名约定：`歌名.mp3` → title=歌名；`歌手 - 歌名.mp3` → artist=歌手、title=歌名（在线下载统一按此命名）。
- `*.lrc`（可选，本期做）：与 mp3 同主文件名，UTF-8，≤256KB。解析 `[mm:ss.xx]` / `[mm:ss.xxx]` 时间标签（支持一行多标签），忽略 `[ti:]` 等元信息，按时间排序，行文本截断到 80 字符。
- `playlist.txt`（可选）：UTF-8，每行一个 mp3 文件名（可省略 `.mp3`），`#` 开头为注释，空行忽略；顺序即默认播放队列。不存在/为空时按文件名排序。
- 文件名清洗（下载入库/上传）：去掉 `\/:*?"<>|` 与控制字符、去首尾空白和点、限长 100 字符；冲突时同名复用已有文件（不覆盖已有曲目），歌词文件仅在本地不存在或为空时写入。
- 匹配规则（`search`）：对关键词与 `title + artist + 文件名` 规范化（去扩展名、大小写、空白、标点、书名号，全角转半角）；命中优先级：完全相等 > 前缀 > 包含；包含匹配按“关键词长度 / 名称长度”和歌单顺序取前 5 个候选；无命中返回空。

### 4.3 在线搜索与下载

**合规说明**：在线源由部署者自行配置（自建或已获授权的音乐 API 服务），本项目不内置任何未授权商业平台的抓取逻辑；使用在线源需遵守目标平台条款与版权法规。

**配置**（`.env` / docker-compose 环境变量或 `application-common.yml`，见 4.8）：`enabled`、`provider`、`base-url`、`cookie`、超时与大小上限。`base-url` 为空或 `enabled=false` 时在线能力关闭，`play_music` 只查本地。

**Provider SPI**

```java
public interface OnlineMusicProvider {
    String name();                                        // "netease"
    boolean isConfigured();
    List<OnlineSong> search(String keyword, int limit);   // 搜索
    OnlineTrack resolve(OnlineSong song);                 // 取音频下载地址 + 可选歌词
}
```

**默认适配器 `NeteaseStyleMusicProvider`**（兼容 NeteaseCloudMusicApi v4 风格接口，base-url 可指向自建服务或局域网服务）：

| 步骤  | 请求                                                                    | 解析                                                                                                                                  |
| --- | --------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------- |
| 搜索  | `GET {base}/search?keywords={kw}&limit={n}&type=1`（带 `cookie` 若配置）    | `result.songs[]` 或 `data.songs[]`：`id`、`name`、歌手（`ar[].name` 或 `artists[].name`）、专辑（`al.name` 或 `album.name`）、时长（`dt` 或 `duration`） |
| 取地址 | `GET {base}/song/url/v1?id={id}&level=standard`（失败回退 `/song/url?id=`） | `data[0].url`；为空表示无版权/需 VIP，跳过该候选                                                                                                   |
| 歌词  | `GET {base}/lyric?id={id}`                                            | `lrc.lyric` 文本（含 LRC 时间标签），原样保存为 `.lrc`                                                                                             |

**选候选规则**：把关键词与每条结果 `title/artist` 同样规范化后按“完全相等 > 前缀 > 包含 > 无匹配但取第一条”选择；若首选无地址（resolve 返回 null/空 url）则顺延下一个候选，最多尝试 `search-limit`（默认 5）个。

**下载入库流程（`OnlineMusicService.searchAndDownload(keyword)`）**

1. 先在曲库按关键词查一次，命中直接返回（调用方已查过则幂等）；
2. `provider.search` → 选候选 → `provider.resolve` 拿 `audioUrl` / `lyricText`；
3. 流式下载到 `${musicDir}/.downloading-<uuid>.part`：连接/读取超时用配置值，边读边累计字节，超过 `max-size-bytes`（默认 50MB）立即中止删除；校验文件头为 mp3（ID3 或帧同步字，复用 `MusicFileService.isMp3`）；
4. `Files.move(..., ATOMIC_MOVE/REPLACE_EXISTING)` 到 `歌手 - 歌名.mp3`（同名已存在则丢弃临时文件、复用已有文件；若此时本地已有同名 `.lrc` 不覆盖）；
5. `lyricText` 非空且通过 UTF-8/大小校验 → 写同主文件名 `.lrc`；
6. 失效 `MusicLibraryService` 目录缓存，返回 `SongInfo`；
7. 任何一步失败：删除临时文件（`finally`），抛业务异常（带可展示原因：搜不到 / 无版权地址 / 下载超时 / 非 mp3 / 文件过大）。
8. 并发去重：按归一化文件名（或关键词）`ConcurrentHashMap` 加锁，两个会话同时点同一首只下载一次，后到者等待/复用结果。

**语音点播时的在线兜底（不阻塞工具线程）**

- `PlayMusicFunction` 本地未命中且在线已配置：调 `MusicPlaybackService.requestOnlinePlay(session, keyword)`（状态 `RESOLVING`，代次 +1，停掉旧音乐），立刻返回 `returnDirect` 确认话术“本地没有《X》，我上网帮你找一下”；
- `MusicPlaybackService` 的虚拟线程执行 `searchAndDownload(keyword)`：
  - 成功：若代次未变且会话仍打开 → `requestPlay(session, song, afterAnnouncement=false)`（此时确认话术早已播完，直接开播并进入队列连播）；代次变了则丢弃（如果文件是本次新下载的，留在曲库里作为缓存，不删）；
  - 失败：`persona.say("网上也没有找到《X》，要不换个歌名试试？")`（按失败原因给不同话术：无版权/下载失败/超时），状态回 IDLE；
  - 超时兜底：整个在线解析设总超时（`online.resolve-timeout-ms`，默认 45s），超时按失败处理。

**Web 端在线搜索下载**：server 进程通过 `GET /api/file/music/online/search` 代理搜索、`POST /api/file/music/online/download` 同步执行 `searchAndDownload` 入库（前端超时放到 180s，页面显示下载中；同一首歌有并发锁）。

### 4.4 工具定义

| 工具名          | 入参                              | returnDirect | 描述要点 / 返回话术                                                                                                                                                                                                                                                           |
| ------------ | ------------------------------- | ------------ | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `play_music` | `songName: string`（可选，空串=随便放一首） | 是            | 描述：“用户想听歌/点播歌曲时调用。用户说了具体歌名或歌手就传原话关键词；只说‘放首歌/随便放一首’时 songName 传空字符串。” 行为：空 → 队列第一首/随机；非空 → 本地匹配命中则 `requestPlay`（返回 `好的，为你播放《晴天》`）；未命中且在线可用 → `requestOnlinePlay`（返回 `本地没有《晴天》，我上网帮你找找`）；未命中且在线不可用 → `曲库里没有找到《晴天》哦`；空曲库 → `曲库还是空的，先让管理员上传歌曲吧`；太忙 → `现在同时在放的歌太多了，稍后再试吧` |
| `list_music` | 无                               | 否            | “用户问有哪些歌/歌单/能放什么歌时调用。” 返回本地曲库歌单文本（最多 30 首、≤800 字）；空曲库返回“曲库里还没有歌曲”                                                                                                                                                                                                     |
| `next_music` | 无                               | 是            | “用户说下一首/换一首时调用。” 队列游标 +1 循环（显式点“下一首”到尾部会回到第一首；无队列则取默认队列第一首），返回 `下一首，《xxx》` → 确认话术后播放并继续连播                                                                                                                                                                             |
| `stop_music` | 无                               | 是            | “用户想停止/关闭音乐时调用。” 停止当前播放、取消在线解析与连播、清当前曲目；返回 `好的，音乐已停止` / `现在没有在播放音乐`（队列保留或清空见 4.5）                                                                                                                                                                                     |

补充：工具返回文本就是 TTS 要念的话，措辞自然简短；工具内**不等待播放/下载完成**；工具自动注册进 `ToolsGlobalRegistry`，角色管理页可按角色/全局启停。

### 4.5 播放编排、连续播放与资源控制

**会话状态机（每个 sessionId 一份）**

```
IDLE ──本地命中/下一首──▶ PENDING（等确认话术 TTS 入队）──▶ PLAYING ──自然播完──▶ 自动接下一首（保持 PLAYING）
  │                                                              │
  ├──在线兜底──▶ RESOLVING（搜索+下载）──成功──▶ PENDING/PLAYING    └─队列播完 / stop / abort / 断连──▶ IDLE
  │                     └─失败──▶ 提示话术 ──▶ IDLE
  └─任何状态收到新请求/打断/关闭：generation + 1，旧任务失效
```

**核心方法（`MusicPlaybackService`）**

- `requestPlay(session, song, afterAnnouncement)`
  1. `generation++` 作废旧待播/解析；若当前 `PLAYING` 则 `player.abort()`（停旧歌发 tts stop）；设置 `current=song`、初始化队列（若为空或当前歌不在队列：队列 = `defaultQueue()`；若歌仍不在其中，队列 = 曲库按文件名排序并定位 cursor）；
  2. 若 `afterAnnouncement=true`：`status=PENDING`，虚拟线程轮询 `player.hasContent()`（≤ `announce-wait-ms` 默认 2s）——一旦确认话术的 TTS 流已进入播放器（或超时 TTS 失败），调用 `player.play(buildMusicFlux(song), null)`；期间 TTS 流还在时，新流进入 `ScheduledPlayer.fluxQueue` 先进先出排队，保证确认话术先播完；每次轮询/play 前校验 `generation` 与 `session.isAudioChannelOpen()`；
  3. 同步给这次 `player.play()` 的 `CompletableFuture<PlaybackResult>` 挂 `whenComplete`（见下）；成功进入 `PLAYING`，并触发预解码下一首（可选优化）。
- `requestOnlinePlay(session, keyword)`：`generation++`、停旧歌、`status=RESOLVING`，虚拟线程 `OnlineMusicService.searchAndDownload(keyword)` 成功后 `requestPlay(session, song, false)`，失败 `persona.say(...)` 回 IDLE。
- `next(session)`：`cursor = (cursor + 1) % queue.size()`（队列空返回 null），`requestPlay(next, true)`；**显式“下一首”永远循环**。
- `stop(session)`：`generation++`；若 `PLAYING/PENDING` 调 `player.abort()`；状态 IDLE、`current=null`、清空队列（下次点播重新建队列；`ChatAbortedEvent` 的打断则保留队列见下）。
- `isMusicPlaying(sessionId)`：`status == PLAYING || status == PENDING || status == RESOLVING` 中 `PLAYING` 用于回声/暂停判定。
- 事件监听：
  - `@EventListener ChatAbortedEvent`：`generation++`；状态置 IDLE、清 `current`；**保留队列与游标**（这样“换一首/下一首”打断后仍能从原队列接着往下取）；
  - `@EventListener ChatSessionClosedEvent`：移除会话全部状态并清理解码缓存引用。

**连续播放（关键设计）**

- 配置 `auto-next: true`（默认开）、`loop: false`（默认关：队列播完就停；设为 true 播完从头循环）。
- 歌曲 A 的 `PlaybackResult` 在 `ScheduledPlayer` 发送线程处理 `Frame.endOf(A)` 时完成（此时 A 的最后一帧刚发完，发送线程还没走到 `sendStop`）。`whenComplete` 回调**在发送线程上同步执行**：
  1. 校验 `generation` 未变、`status == PLAYING`、`result == COMPLETED`、会话打开；否则忽略（`STOPPED` 来自打断/停止，`FAILED` 走失败处理）；
  2. 计算下一首 B：`cursor + 1 < queue.size()`，或 `loop=true` 时回绕；否则队列播完 → 状态 IDLE、`current=null`，不干预播放器（发送线程正常 `sendStop` → `tts stop` → 设备回 `LISTENING`）；
  3. 有 B 时**同步调用** `player.play(buildMusicFlux(B), null)` 并挂上 B 的 `whenComplete`（递归）：因为此时旧流 `fluxDisposable` 已为 null、发送线程还活着（`running=true`、`generation` 未变），`play()` 会立刻订阅 B，帧排到 `SENTENCE_GAP_MARKER`（4 帧 = 240ms 句间静音）之后——发送线程继续用同一轮循环发 B 的帧，**中间不下发 `tts stop`/`tts start`**，设备保持 SPEAKING，实现无缝连播；B 解码期间发送线程用静音帧（`sendSilenceFrame`）维持 60ms 时间轴；
  4. 若 B `FAILED`（解码失败）：跳过 B 尝试下一首，连续失败达到队列长度则 `persona.say("抱歉，后面的歌播放失败了")` 并回 IDLE。
- **预解码**：`MusicDecodeCache`（LRU，默认 2 首）在 A 开始播放时后台解码 B 的 `List<Speech>`（受解码信号量限制），连播时直接取缓存构造 `Flux.fromIterable`，切歌几乎无额外静音；缓存存的是已解码 PCM 分块（一首约 8–15MB），超限/会话结束/曲库变更时淘汰。
- 预解码/切换在 `Flux.defer` + `boundedElastic` 上执行，不阻塞发送线程；`whenComplete` 里只做轻量判断与 `play()` 注册。

**打断、停止与状态**

- 播放中用户说话：`abortDialogue(BARGE_IN)` → `persona.interrupt()` + `player.abort()`（`ScheduledPlayer.stop()` 让未完成 future 以 `STOPPED` 结算，发送线程退出并清空队列、发 `tts stop`）→ `ChatAbortedEvent` 让音乐状态回 IDLE（保留队列）。随后用户的话进入 LLM，如“停一下” → `stop_music` 清队列；“换一首” → `next_music` 按保留的队列切下一首；其他话 → 正常回复，原队列保留（下次说“继续放”可再播？本期不做“继续”，保留队列只服务“下一首”）。
- 设备按键/唤醒词发 `abort` 或 `goodbye`：同上走 `abortDialogue`；`goodbye` 关闭会话触发 `ChatSessionClosedEvent` 全清。
- `stop_music`：停止并清队列；`next_music`：显式循环取下一首。
- 空闲超时：音乐/连播期间状态 `SPEAKING`，`InactiveSessionChecker` 跳过；每帧 `player` 都 `session.markActive()`；队列播完或 stop 后回 `LISTENING` 恢复常规超时。

**音频流构造 `buildMusicFlux(SongInfo song)`**

- `Flux.defer` 惰性执行、`boundedElastic` 上解码；无 LRC：`AudioUtils.readAsPcmChunks(path)` → 每块 `Speech(chunk)`，第一块带 `title`；
- 有 LRC：整首 PCM 按歌词时间轴切段（16kHz/16bit 单声道每毫秒固定 32 字节）：第 0 段 `[0, t1)` 文本=歌名（前奏），之后第 i 行 `[ti, t(i+1))` 文本=歌词行（空文本行保留时间边界但不出文本），末行到结尾；每段 PCM 再按 1920 字节切成块，段首块带行文本；时间越界按 PCM 实际长度截断；每行文本对应一次 `tts sentence_start`（设备显示歌词 + 喂 `recentlySpoke` 回声匹配）；`Speech.text` 非空时 `ScheduledPlayer` 会顺带发一条 emotion 报文（可接受，后续可加开关）；
- 资源控制：全进程 `Semaphore(max-concurrent-decode=2)` 限制同时解码；解码后 PCM 超过 `max-decoded-bytes`（40MB ≈ 21 分钟）视为失败并提示“这首歌太长了”；解码完成释放许可，`Flux.doFinally` 兜底释放。

### 4.6 与打断、回声、状态的配合

设备 `aec=false`，服务端靠文本回声匹配兜底，音乐与 TTS 的差异处理：

1. **音乐阶段不因 STT 中间文本暂停**：`DialogueService.onSttPartialText` 开头判断 `musicPlaybackService.isMusicPlaying(sessionId)` → 只 `bargeIn.set(true)` 并 return，不做 `player.pause(5s)`；音乐阶段 `isMusicPlaying` 含 RESOLVING/PENDING（在线找歌时也不能乱暂停）。
2. **终稿裁决沿用 `resolveBargeIn`**：先 `isEcho`（`Player.recentlySpoke` 对歌名与 LRC 每行歌词做匹配，命中 → `releaseDiscardedTurn` 丢弃本轮识别，不调 LLM 分类）；再 `isBackchannel`/`endsWithQuestion`/`AddresseeClassifier.judge`；判为对设备说话 → `markInterrupted` + `abortDialogue(BARGE_IN)` 停音乐 → 新话进 `handleText` → LLM 调 `stop_music`/`next_music`/`play_music` 或普通回复；非对机说话 → `resume()` 续播（音乐阶段没暂停，resume 为无操作）。
3. **回声丢弃后保持 SPEAKING**：`startStt` 会把状态切 `LISTENING`，回声丢弃时 `releaseDiscardedTurn` 切 `IDLE`；若此时 `isMusicPlaying` 且 `player.hasContent()`，把状态补回 `SPEAKING`（在回声丢弃/`releaseDiscardedTurn` 路径处理），保证状态与音乐播放一致。
4. **无 LRC 歌曲**：只能匹配歌名；若设备本地 AEC 失效导致歌声进 STT，会落到 `AddresseeClassifier`（多一次 LLM 调用，通常判 NOT_DIRECTED 续播）。已知限制，建议常放歌曲配 `.lrc`。
5. **状态与超时**：见 4.5；`goodbye`/断连/关闭见 4.5。

### 4.7 时序图

**点播（本地命中 / 在线兜底）**

```mermaid
%%{init: {"sequence": {"useMaxWidth": false, "actorFontSize": 16, "messageFontSize": 16, "noteFontSize": 15, "actorMargin": 40, "messageMargin": 35}}}%%
sequenceDiagram
    autonumber
    participant ESP as ESP32
    participant DS as DialogueService
    participant P as Persona
    participant T as PlayMusicFunction
    participant LIB as MusicLibraryService
    participant ON as OnlineMusicService
    participant MS as MusicPlaybackService
    participant PL as ScheduledPlayer

    ESP->>DS: 语音“放首晴天”（listen start + 音频帧）
    DS->>DS: VAD → STT → handleText()
    DS->>P: chat(userMessage)
    P->>P: ChatModel tool_call: play_music("晴天")
    P->>T: 执行工具
    T->>LIB: search("晴天")
    alt 本地命中
        LIB-->>T: SongInfo
        T->>MS: requestPlay(session, song, afterAnnouncement=true)
        T-->>P: returnDirect "好的，为你播放《晴天》"
    else 本地未命中且在线已配置
        LIB-->>T: 空
        T->>MS: requestOnlinePlay(session, "晴天")（后台虚拟线程）
        T-->>P: returnDirect "本地没有《晴天》，我上网帮你找找"
        MS->>ON: searchAndDownload("晴天")
        ON-->>MS: SongInfo（已下载到 uploads/music）
        MS->>PL: requestPlay(session, song, afterAnnouncement=false)
    end
    P->>PL: TTS 确认话术（tag=TurnReplyTag）
    PL-->>ESP: tts start / sentence_start / Opus帧 / tts stop
    MS->>PL: play(buildMusicFlux(song), tag=null)（确认话术流还在则进入 fluxQueue 排队）
    PL-->>ESP: tts start / sentence_start(歌名或歌词) / 每60ms Opus帧
```

**连续播放自动接歌（发送线程回调）**

```mermaid
%%{init: {"sequence": {"useMaxWidth": false, "actorFontSize": 16, "messageFontSize": 16, "noteFontSize": 15, "actorMargin": 40, "messageMargin": 35}}}%%
sequenceDiagram
    autonumber
    participant ESP as ESP32
    participant PL as ScheduledPlayer
    participant MS as MusicPlaybackService
    participant DC as MusicDecodeCache
    participant LIB as MusicLibraryService

    Note over PL: 正在发歌曲 A 的帧（每60ms一帧）
    PL->>PL: 处理 Frame.endOf(A) → A 的 future 完成 COMPLETED
    PL-->>MS: whenComplete（发送线程同步回调）
    MS->>MS: 校验 generation/状态/auto-next → 取下一首 B
    MS->>PL: 同步 player.play(buildMusicFlux(B), tag=null)
    PL->>PL: B 帧排在 SENTENCE_GAP（240ms 静音）之后
    PL-->>ESP: 继续发 B 的 sentence_start + Opus 帧（无 tts stop / start）
    Note over MS,DC: 同时后台预解码 B（LRU）→ 连播时直接命中缓存
    Note over PL,MS: 队列播完 → 状态 IDLE → 发送线程正常 sendStop → tts stop → LISTENING
```

### 4.8 配置项

`application-common.yml` 中新增（`XIAOZHI_MUSIC_ONLINE_*` 环境变量可覆盖，docker-compose/.env 里配）：

```yaml
xiaozhi:
  music:
    max-concurrent-decode: 2          # 全进程同时解码歌曲数上限
    max-decoded-bytes: 41943040       # 解码后 PCM 上限（约 21 分钟 / 40MB）
    announce-wait-ms: 2000            # 等确认话术 TTS 入队的最长时间
    lyric-line-max-chars: 80          # 单行歌词下发设备字符上限
    list-max-songs: 30                # list_music 返回给 LLM 的歌曲数上限
    auto-next: true                   # 播完自动接下一首
    loop: false                       # 队列播完是否循环
    preload-next: true                # 预解码下一首
    online:
      enabled: false                  # 配好 base-url 后置 true
      provider: netease               # 适配器类型（NeteaseCloudMusicApi 风格）
      base-url: ""                    # 例：http://192.168.1.8:3000（WSL 容器可用宿主网关或局域网地址）
      cookie: ""                      # 可选，需要登录的接口
      timeout-ms: 15000               # 单次 HTTP 超时
      resolve-timeout-ms: 45000       # 语音点播在线解析总超时
      max-size-bytes: 52428800        # 下载上限 50MB
      search-limit: 5                 # 搜索条数 / 最多尝试候选数
```

### 4.9 Web 音乐管理

**页面（`web/src/views/MusicView.vue`，路由 `/music`，菜单「音乐管理」）**

- 标签页 1「本地曲库」：
  - 表格：序号、歌名、歌手、大小、是否有歌词、是否在歌单；支持刷新；
  - 上传歌曲：多选 `.mp3`（逐个上传显示进度/结果，≤50MB）；每行可上传/替换 `.lrc` 歌词；
  - 删除歌曲（确认弹窗，同时删歌词）；
  - 歌单顺序：当前歌单列表可上移/下移/移除，从曲库勾选加入，保存写入 `playlist.txt`；
  - （可选）试听：走 `GET /api/file/music/stream?name=` 流式返回 mp3，`<audio controls>` 播放；不做则省略。
- 标签页 2「在线搜索」：
  - 搜索框 + 按钮；顶部提示在线源状态（未配置时提示去配置 `xiaozhi.music.online` 而不是报错）；
  - 结果表格：歌名、歌手、专辑、时长、来源 + 「下载」按钮；下载中 loading，成功刷新本地曲库并提示“已加入曲库”，失败提示原因；已在本地曲库的结果标注“已在曲库”（仍可点下载，服务端幂等）。

**后端接口（`MusicController`，`/api/file/music` 前缀）**

| 方法/路径                                        | 用途       | 权限码                                | 说明                                                                |
| -------------------------------------------- | -------- | ---------------------------------- | ----------------------------------------------------------------- |
| `GET /api/file/music`                        | 本地曲库列表   | `system:music:api:list`            | 返回 `SongInfo[]` + 歌单顺序                                            |
| `POST /api/file/music`                       | 上传 mp3   | `system:music:api:upload`          | 沿用 `MusicFileService.save`（原 `system:file:api:upload` 改为新权限码）     |
| `POST /api/file/music/lyric?name=xxx.mp3`    | 上传/替换歌词  | `system:music:api:upload`          | multipart `file`，校验 UTF-8/大小，写同名 `.lrc`                           |
| `DELETE /api/file/music?name=xxx.mp3`        | 删除歌曲及其歌词 | `system:music:api:delete`          | 同步从 `playlist.txt` 移除该行                                           |
| `GET /api/file/music/playlist`               | 读取歌单     | `system:music:api:list`            | 返回有序文件名列表                                                         |
| `PUT /api/file/music/playlist`               | 保存歌单     | `system:music:api:playlist`        | body `{songs:[...]}`，自动过滤不存在文件                                    |
| `GET /api/file/music/online/search?keyword=` | 在线搜索     | `system:music:api:online:search`   | 返回 `{enabled, provider, items:[OnlineSong]}`；未配置时 `enabled=false` |
| `POST /api/file/music/online/download`       | 在线下载入库   | `system:music:api:online:download` | body `OnlineSong`（或 keyword 自动选歌）；返回 `SongInfo`；幂等；前端超时 180s      |
| `GET /api/file/music/stream?name=`（可选）       | 网页试听     | `system:music:api:list`            | 流式返回 mp3，用于 `<audio>`                                             |

**数据库迁移 `V92__add_music_management_permissions.sql`**

- 复用 `V5` 模式：插入菜单权限 `system:music`（name「音乐管理」、path `/music`、component `page/Music`、icon 取前端已支持的图标名、sort 排在设备/角色之后）；插入上表各 API 子权限（parentId 指向菜单）；把这一组权限授予 `authRoleId=1`（管理员），普通角色不授予；
- 不需要改表结构。

**前端接线**：`ROUTES.MUSIC`、`router/index.ts` 路由项（`requiresAuth: true, permission: 'system:music'`）、`services/music.ts`、`services/api.ts` 路径常量、`menuIcons.ts` 图标、`locales` 中英文文案；页面沿用项目现有 ant-design 组件与表格/表单风格。

## 5. 边界与异常处理

| 场景                    | 处理                                                                                                                  |
| --------------------- | ------------------------------------------------------------------------------------------------------------------- |
| 曲库为空                  | `play_music` 提示上传；在线可用时未命中可走在线下载                                                                                    |
| 本地匹配不到 + 在线未配置        | 返回“曲库里没有找到《X》哦”                                                                                                     |
| 本地匹配不到 + 在线已配置        | 播报“我上网帮你找一下”→ 后台搜索下载 → 成功自动播放；失败 `persona.say` 说明原因                                                                 |
| 在线搜不到 / 候选无版权地址       | 顺延候选，都失败 → 提示“网上也没有找到《X》”                                                                                           |
| 下载超时 / 超 50MB / 非 mp3 | 删除临时文件，提示“这首歌下载失败了”；已下载入库的同名文件不覆盖                                                                                   |
| 两处同时点/下载同一首           | 按归一化名加锁去重，只下载一次                                                                                                     |
| 在线解析中用户又说别的/打断/断连     | generation 失效，解析线程丢弃结果（已下载文件留作缓存）；`persona.say` 前校验会话                                                               |
| 歌名多候选 / 同名            | 精确 > 前缀 > 包含，取第一个并报歌名；冲突文件名复用已有文件                                                                                   |
| mp3 损坏 / 解码异常         | `PlaybackResult.FAILED` → 跳过到下一首（连续失败到队列长度则提示失败并回 IDLE）                                                             |
| 歌曲过长（PCM 超上限）         | 拒绝并提示“这首歌太长了”                                                                                                       |
| 并发解码超上限               | 提示“现在同时在放的歌太多了，稍后再试吧”                                                                                               |
| 确认话术 TTS 失败           | 等待超时后仍直接播放音乐                                                                                                        |
| 确认话术还没播完              | `player.play()` 自动进 `fluxQueue` 先进先出排队                                                                              |
| 连播中途用户“下一首”/“停一下”/追问  | 打断流程 → `abortDialogue(BARGE_IN)` 停播发 tts stop、`ChatAbortedEvent` 置 IDLE 保留队列 → LLM 调 `next_music`/`stop_music`/普通回复 |
| 连播到最后一首（`loop=false`） | 正常 `tts stop` 回 LISTENING，状态 IDLE；显式 “下一首” 循环回第一首                                                                   |
| 播放中设备断连 / 会话关闭        | `PersonaCleanup` 停播放器；`ChatSessionClosedEvent` 清状态与缓存引用                                                             |
| 播放中收到 goodbye         | `abortDialogue(DEVICE_GOODBYE)` 停播并关闭会话                                                                             |
| 文件名含路径符 / 穿越          | 曲库只返回目录内扫描文件名；所有 `resolve` 都 `normalize + startsWith(musicDir)` 校验                                                  |
| 在线源未配置/不可达            | Web 搜索提示未启用；下载返回可读错误；语音点播按“在线不可用”处理                                                                                 |
| 工具被角色禁用               | 模型看不到工具，走普通对话                                                                                                       |
| 歌词文件非法                | 上传/下载校验失败则忽略歌词（歌曲仍可播），上传时直接报错                                                                                       |

## 6. 测试计划

### 6.1 单元测试

- `MusicLibraryServiceTest`：扫描排序、歌名/歌手/包含匹配优先级、规范化（书名号/空白/大小写/全角）、playlist 过滤、LRC 解析（多时间标签、空行、元信息、越界）、路径穿越拒绝、空目录。
- `MusicFileServiceTest`（扩展）：`.lrc` 上传成功/超限/非 UTF-8 拒绝；`list` 过滤临时文件与 `.lrc`；`delete` 同步删歌词并从歌单移除；`savePlaylist` 过滤不存在文件。
- `OnlineMusicServiceTest`（用 JDK `HttpServer` 或 MockWebServer 起假音乐 API）：搜索解析（`ar/al/dt` 与 `artists/album/duration` 两种字段）、候选顺延（首选无 url）、下载成功（mp3 头校验、临时文件原子移动、歌词保存、去重锁、同名复用）、非 mp3/超限/超时/HTTP 错误的失败分支与临时文件清理。
- `MusicPlaybackServiceTest`（Mock `ChatSession`/`Player`/`OnlineMusicService`）：确认话术先入队再播音乐（顺序断言）、等待超时后直接播、`requestOnlinePlay` 成功/失败/代次失效、`ChatAbortedEvent` 取消待播且保留队列、`stop` 后 `next` 行为、`next` 循环取歌、并发许可耗尽提示、`ChatSessionClosedEvent` 清理、**连播**（COMPLETED 回调同步 `play(next)`、队列播完不续播、`loop=true` 回绕、FAILED 跳过）。
- `PlayMusicFunctionTest` 等：本地命中/未命中/在线兜底/空曲库/随机/stop/next/list 的返回值与调用参数。
- `DialogueService` 相关测试（扩展 `DialogueServiceAudioTest`）：音乐播放中 partial 不 pause、回声丢弃后状态回 SPEAKING。
- `MusicController` 测试：各接口权限注解、参数校验、审计注解、未配置在线源时的返回。
- 前端：`MusicView` 相关 service/工具函数单测（如项目有同类测试规范）。

### 6.2 接口/联调

1. 上传 mp3（带 `.lrc` 与不带各一首）→ 列表、删除、歌单排序、上传歌词接口逐一验证；
2. 配置在线源（自建 NeteaseCloudMusicApi 风格服务）→ Web 在线搜索 → 下载入库 → 本地曲库出现该歌与歌词；
3. 真实 ESP32：
   - “放首歌”→ 先确认话术再播歌，播完自动接下一首，直到队列播完；`docker logs xiaozhi-dialogue` 看开始播放/自动接歌日志；
   - “播放《歌名》”本地命中；说一首本地没有的歌（在线已配置）→ 提示上网找 → 几秒后开始播放，且曲库里多出该 mp3；
   - 播放/连播中按键或唤醒打断 → 立即停；说“下一首”→ 切歌并继续连播；说“停一下”→ 停播并回应；
   - 连播中自然切歌点听感（应无 tts stop/start、基本无缝）；队列播完直接说“你好”能正常对话；
   - 两台设备同时点不同歌互不干扰；同时点同一首未下载的歌只下载一次；
   - 在 Web 管理页面删除正在播放的歌/改歌单（下一条语音命令生效即可，不要求实时打断）；
   - 角色禁用 `play_music` 后说“放首歌”不再调用工具；
   - 关闭/断网/`goodbye` 后日志确认发送线程与状态清理。

## 7. 部署步骤（本地 WSL Docker 环境）

1. **开发**：在 `D:\source\esp32-service\xiaozhi-esp32-server-java`（git 仓库，IDEA）修改；改动文件同步到 WSL `/home/bdq/xiaozhi` 保持两边源码一致；

2. **构建后端**（Windows 已有 JDK 21 + Maven 3.9.16 + 本地 `.m2` 缓存）：
   
   ```bash
   cd /d D:\source\esp32-service\xiaozhi-esp32-server-java
   mvn -s scripts/maven-settings.xml -DskipTests -pl xiaozhi-server,xiaozhi-dialogue -am package
   ```
   
   产物：`xiaozhi-dialogue/target/xiaozhi-dialogue-7.0.0-exec.jar`、`xiaozhi-server/target/xiaozhi-server-*.jar`；

3. **构建前端**（Windows Node 24 / npm 11，或 `docker compose -f docker-compose.yml -f docker-compose.build.yml build web`）：
   
   ```bash
   cd /d D:\source\esp32-service\xiaozhi-esp32-server-java\web
   npm ci
   npm run build-only
   ```
   
   产物 `web/dist/`；

4. **替换容器内容并重启**（WSL Ubuntu；先备份）：
   
   ```bash
   mkdir -p /home/bdq/xiaozhi/backup
   docker cp xiaozhi-dialogue:/app/xiaozhi-dialogue.jar /home/bdq/xiaozhi/backup/xiaozhi-dialogue.jar.$(date +%s)
   docker cp xiaozhi-server:/app/xiaozhi-server.jar /home/bdq/xiaozhi/backup/xiaozhi-server.jar.$(date +%s)
   docker cp /mnt/d/source/esp32-service/xiaozhi-esp32-server-java/xiaozhi-dialogue/target/xiaozhi-dialogue-7.0.0-exec.jar xiaozhi-dialogue:/app/xiaozhi-dialogue.jar
   docker cp /mnt/d/source/esp32-service/xiaozhi-esp32-server-java/xiaozhi-server/target/xiaozhi-server-*.jar xiaozhi-server:/app/xiaozhi-server.jar
   docker cp /mnt/d/source/esp32-service/xiaozhi-esp32-server-java/web/dist/. xiaozhi-web:/usr/share/nginx/html/
   docker restart xiaozhi-dialogue xiaozhi-server
   docker logs -f --tail 100 xiaozhi-server | grep -i -E "Flyway|Migrat|Started XiaozhiApplication"
   ```
   
   - `xiaozhi-server` 启动时 Flyway 自动执行 `V92` 迁移（新增菜单与权限），日志确认 `Successfully applied 1 migration`；
   - 浏览器强制刷新（Ctrl+F5）后侧边栏出现「音乐管理」；
   - 注意：`docker cp` 的 jar/dist 在 `docker compose up --force-recreate`/重建容器后会丢失；长期生效需 compose 挂载 jar 与 dist，或本地构建镜像（待确认第 9 节）。WSL 的 `docker-compose.yml` 已带 JDWP 调试端口（5004/5005）与 `JAVA_TOOL_OPTIONS`，重启后保留；

5. **在线源配置**：在 WSL `/home/bdq/xiaozhi/.env` 增加 `XIAOZHI_MUSIC_ONLINE_ENABLED=true`、`XIAOZHI_MUSIC_ONLINE_BASE_URL=http://...`（或 `application-common.yml` 配置），`docker compose up -d` 让环境变量生效（注意这会重建容器，需重新 cp jar 或在重建后再 cp）；

6. **冒烟验证**：容器 healthy、日志正常、Web 音乐管理可上传/搜索/下载、按 6.2 设备联调；

7. **回滚**：备份 jar/dist 拷回容器并 `docker restart`（V92 迁移为新增权限数据，回滚无需删表；如需清理可手工删 `system:music*` 权限行）。

## 8. 风险与后续优化

- **内存峰值**：整首 mp3 解码到内存 + 预解码缓存（2 首），靠 `max-concurrent-decode=2`、`max-decoded-bytes`、LRU(2) 兜底；后续可做流式分块解码或磁盘 Opus 缓存（二次播放零解码、连播瞬时切换）。
- **无 LRC + 无 AEC 的歌声回声**：额外 LLM 分类延迟/费用；建议常放歌曲带 `.lrc` 或后续提高判定门槛。
- **在线源可用性/版权**：取决于部署者配置的服务；适配器对超时、字段兼容（`ar/al/dt` 与 `artists/album/duration`）做降级；不可用时自动退回本地模式。
- **歌词刷 emotion 报文**：LRC 逐行下发每行发一次 emotion；后续可在 `Player` 加开关。
- **Web 试听与部署持久化**：按第 9 节确认。

## 9. 已确认决策与实施说明

1. **在线源**：代码与配置预留（`OnlineMusicProvider` SPI + `NeteaseStyleMusicProvider` 适配器 + `OnlineMusicService`），`enabled=false`、`base-url` 留空即关闭；配置后 Web「在线搜索」与语音点播兜底自动生效。合规责任由部署者承担。
2. **连续播放**：默认 `auto-next=true`、`loop=false`（队列播完即停）；显式“下一首”循环取歌。`ScheduledPlayer` 的 `play()` future 在发送线程完成时同步接下一首，中间无 tts stop/start；`MusicDecodeCache` 预解码下一首缩短静音。
3. **Web 试听**：已实现 `GET /api/file/music/stream`（`Resource` 响应，浏览器 `<audio>` 经 blob 播放），音乐管理页「本地曲库」每行可试听/停止。
4. **部署持久化**：WSL 部署目录 `/home/bdq/xiaozhi/deploy/`（`xiaozhi-server.jar`、`xiaozhi-dialogue.jar`、`web/`）已通过 `docker-compose.yml` 只读挂载进容器；`docker compose up -d` 重建容器后仍使用新版本。
5. **实现补充**：
   - 曲库/在线服务位于 `com.xiaozhi.music`（xiaozhi-service 模块），`DialogueApplication` 组件扫描已加入 `com.xiaozhi.music`，架构守卫测试同步移除该包“dialogue 不扫描”的豁免；
   - `DialogueService` 在 `musicPlaybackService == null` 时按非音乐路径处理，兼容单测与降级；
   - Web 健康检查由 `localhost` 改为 `127.0.0.1`（原容器内解析到 IPv6 导致长期 unhealthy，非本次引入）。
