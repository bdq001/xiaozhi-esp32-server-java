package com.xiaozhi.dialogue.llm.tool.function;

import com.xiaozhi.ai.llm.tool.ToolCallStringResultConverter;
import com.xiaozhi.ai.llm.tool.XiaozhiToolMetadata;
import com.xiaozhi.ai.tool.ToolsGlobalRegistry;
import com.xiaozhi.ai.tool.session.ToolSession;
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

/** 停止音乐并清空播放队列；returnDirect=true */
@Component
public class StopMusicFunction implements ToolsGlobalRegistry.GlobalFunction {

    private static final String TOOL_NAME = "stop_music";

    @Resource
    private SessionManager sessionManager;

    @Resource
    private MusicPlaybackService musicPlaybackService;

    private final ToolCallback toolCallback = FunctionToolCallback
            .builder(TOOL_NAME, (Map<String, String> params, ToolContext toolContext) -> stop(toolContext))
            .toolMetadata(new XiaozhiToolMetadata(true))
            .description("当用户想停止播放音乐、关闭音乐、别放了时调用。")
            .inputSchema("""
                    {
                      "type": "object",
                      "properties": {}
                    }
                    """)
            .inputType(Map.class)
            .toolCallResultConverter(ToolCallStringResultConverter.INSTANCE)
            .build();

    private String stop(ToolContext toolContext) {
        ChatSession session = ToolContextSessions.sessionOf(sessionManager, toolContext);
        if (session == null) {
            return "当前会话不可用";
        }
        boolean stopped = musicPlaybackService.stop(session);
        return stopped ? "好的，音乐已停止" : "现在没有在播放音乐";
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
        return "停止播放音乐";
    }
}
