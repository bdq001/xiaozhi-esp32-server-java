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
import jakarta.annotation.Resource;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.stereotype.Component;

import java.util.Map;

/** 下一首 / 换一首；按当前队列循环取歌，returnDirect=true */
@Component
public class NextMusicFunction implements ToolsGlobalRegistry.GlobalFunction {

    private static final String TOOL_NAME = "next_music";

    @Resource
    private SessionManager sessionManager;

    @Resource
    private MusicPlaybackService musicPlaybackService;

    private final ToolCallback toolCallback = FunctionToolCallback
            .builder(TOOL_NAME, (Map<String, String> params, ToolContext toolContext) -> next(toolContext))
            .toolMetadata(new XiaozhiToolMetadata(true))
            .description("当用户说下一首、换一首、换首歌时调用。")
            .inputSchema("""
                    {
                      "type": "object",
                      "properties": {}
                    }
                    """)
            .inputType(Map.class)
            .toolCallResultConverter(ToolCallStringResultConverter.INSTANCE)
            .build();

    private String next(ToolContext toolContext) {
        ChatSession session = ToolContextSessions.sessionOf(sessionManager, toolContext);
        if (session == null || !session.isAudioChannelOpen()) {
            return "当前会话不可用";
        }
        SongInfo next = musicPlaybackService.nextSong(session.getSessionId());
        if (next == null) {
            return "曲库里还没有可以播放的歌曲";
        }
        musicPlaybackService.requestPlay(session, next, true);
        return "下一首，《" + next.title() + "》";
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
        return "播放下一首";
    }
}
