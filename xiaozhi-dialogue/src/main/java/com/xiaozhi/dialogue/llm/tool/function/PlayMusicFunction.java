package com.xiaozhi.dialogue.llm.tool.function;

import com.xiaozhi.ai.llm.tool.ToolCallStringResultConverter;
import com.xiaozhi.ai.llm.tool.XiaozhiToolMetadata;
import com.xiaozhi.ai.tool.ToolsGlobalRegistry;
import com.xiaozhi.ai.tool.session.ToolSession;
import com.xiaozhi.common.model.music.SongInfo;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.communication.common.SessionManager;
import com.xiaozhi.dialogue.llm.tool.ToolContextSessions;
import com.xiaozhi.dialogue.music.MusicPlaybackService;
import com.xiaozhi.music.online.OnlineMusicService;
import com.xiaozhi.music.service.MusicLibraryService;
import jakarta.annotation.Resource;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * 语音点播：本地曲库优先，未命中且在线源可用时转后台在线搜索下载。
 * returnDirect=true，返回的话术直接由 TTS 播报。
 */
@Component
public class PlayMusicFunction implements ToolsGlobalRegistry.GlobalFunction {

    private static final String TOOL_NAME = "play_music";
    private static final int MAX_KEYWORD_LENGTH = 50;

    @Resource
    private SessionManager sessionManager;

    @Resource
    private MusicLibraryService musicLibraryService;

    @Resource
    private OnlineMusicService onlineMusicService;

    @Resource
    private MusicPlaybackService musicPlaybackService;

    private final ToolCallback toolCallback = FunctionToolCallback
            .builder(TOOL_NAME, (Map<String, String> params, ToolContext toolContext) -> play(params, toolContext))
            .toolMetadata(new XiaozhiToolMetadata(true))
            .description("当用户想听歌、点播歌曲、放点音乐时调用。用户说了具体歌名或歌手，就传用户原话里的关键词；"
                    + "用户只说“放首歌/随便放一首/来点音乐”时 songName 传空字符串。")
            .inputSchema("""
                    {
                      "type": "object",
                      "properties": {
                        "songName": {
                          "type": "string",
                          "description": "要播放的歌名或歌手关键词；用户没指定具体歌曲时传空字符串"
                        }
                      }
                    }
                    """)
            .inputType(Map.class)
            .toolCallResultConverter(ToolCallStringResultConverter.INSTANCE)
            .build();

    private String play(Map<String, String> params, ToolContext toolContext) {
        ChatSession session = ToolContextSessions.sessionOf(sessionManager, toolContext);
        if (session == null || !session.isAudioChannelOpen()) {
            return "当前会话不可用，播放不了音乐";
        }
        String keyword = params == null ? null : params.get("songName");
        keyword = keyword == null ? "" : keyword.trim();
        if (keyword.length() > MAX_KEYWORD_LENGTH) {
            keyword = keyword.substring(0, MAX_KEYWORD_LENGTH);
        }
        if (keyword.isEmpty()) {
            List<String> queue = musicLibraryService.defaultQueue();
            if (queue.isEmpty()) {
                return "曲库还是空的，先让管理员上传几首歌吧";
            }
            String pick = queue.get(ThreadLocalRandom.current().nextInt(queue.size()));
            SongInfo song = musicLibraryService.findByFileName(pick);
            if (song == null) {
                return "曲库里没有找到可播放的歌曲";
            }
            musicPlaybackService.requestPlay(session, song, true);
            return "好的，为你播放《" + song.title() + "》";
        }
        List<SongInfo> matches = musicLibraryService.search(keyword);
        if (!matches.isEmpty()) {
            SongInfo song = matches.get(0);
            musicPlaybackService.requestPlay(session, song, true);
            return "好的，为你播放《" + song.title() + "》";
        }
        if (onlineMusicService.isAvailable()) {
            musicPlaybackService.requestOnlinePlay(session, keyword);
            return "本地没有《" + keyword + "》，我上网帮你找一下";
        }
        return "曲库里没有找到《" + keyword + "》哦";
    }

    @Override
    public ToolCallback getFunctionCallTool(ToolSession toolSession) {
        return toolCallback;
    }

    @Override
    public String getToolName() {
        return TOOL_NAME;
    }

    @Override
    public String getToolDescription() {
        return "播放音乐";
    }
}
