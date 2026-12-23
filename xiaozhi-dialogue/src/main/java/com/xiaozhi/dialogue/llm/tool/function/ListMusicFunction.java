package com.xiaozhi.dialogue.llm.tool.function;

import com.xiaozhi.ai.llm.tool.ToolCallStringResultConverter;
import com.xiaozhi.ai.llm.tool.XiaozhiToolMetadata;
import com.xiaozhi.ai.tool.ToolsGlobalRegistry;
import com.xiaozhi.ai.tool.session.ToolSession;
import com.xiaozhi.common.model.music.SongInfo;
import com.xiaozhi.communication.common.SessionManager;
import com.xiaozhi.dialogue.llm.tool.ToolContextSessions;
import com.xiaozhi.music.config.MusicProperties;
import com.xiaozhi.music.service.MusicLibraryService;
import jakarta.annotation.Resource;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Map;

/** 查询本地曲库列表：returnDirect=false，由 LLM 根据列表组织自然语言回答 */
@Component
public class ListMusicFunction implements ToolsGlobalRegistry.GlobalFunction {

    private static final String TOOL_NAME = "list_music";
    private static final int MAX_TEXT_CHARS = 800;

    @Resource
    private SessionManager sessionManager;

    @Resource
    private MusicLibraryService musicLibraryService;

    @Resource
    private MusicProperties musicProperties;

    private final ToolCallback toolCallback = FunctionToolCallback
            .builder(TOOL_NAME, (Map<String, String> params, ToolContext toolContext) -> list(toolContext))
            .toolMetadata(new XiaozhiToolMetadata(false))
            .description("当用户问有哪些歌、歌单里有什么歌、能放什么歌时调用，返回本地曲库里可点播的歌曲列表。")
            .inputSchema("""
                    {
                      "type": "object",
                      "properties": {}
                    }
                    """)
            .inputType(Map.class)
            .toolCallResultConverter(ToolCallStringResultConverter.INSTANCE)
            .build();

    private String list(ToolContext toolContext) {
        if (ToolContextSessions.sessionOf(sessionManager, toolContext) == null) {
            return "当前会话不可用";
        }
        List<SongInfo> songs = musicLibraryService.listSongs();
        if (songs.isEmpty()) {
            return "曲库里还没有歌曲";
        }
        int limit = Math.max(1, musicProperties.getListMaxSongs());
        StringBuilder sb = new StringBuilder("本地曲库共 ").append(songs.size()).append(" 首歌：");
        int shown = 0;
        for (SongInfo song : songs) {
            if (shown >= limit) {
                break;
            }
            String item = StringUtils.hasText(song.artist())
                    ? song.title() + "（" + song.artist() + "）" : song.title();
            if (sb.length() + item.length() + 1 > MAX_TEXT_CHARS) {
                break;
            }
            if (shown > 0) {
                sb.append("、");
            }
            sb.append(item);
            shown++;
        }
        if (shown < songs.size()) {
            sb.append(" 等");
        }
        return sb.toString();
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
        return "获取歌曲列表";
    }
}
