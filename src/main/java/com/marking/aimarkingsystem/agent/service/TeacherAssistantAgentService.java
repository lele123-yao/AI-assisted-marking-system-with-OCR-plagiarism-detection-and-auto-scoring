package com.marking.aimarkingsystem.agent.service;

import com.marking.aimarkingsystem.agent.core.AgentResult;
import com.marking.aimarkingsystem.agent.core.AgentTraceContext;
import com.marking.aimarkingsystem.agent.core.ReActAgentExecutor;
import com.marking.aimarkingsystem.agent.dto.AgentChatRequest;
import com.marking.aimarkingsystem.agent.memory.AgentMemoryService;
import com.marking.aimarkingsystem.agent.session.AgentSessionService;
import com.marking.aimarkingsystem.agent.session.ChatMessage;
import com.marking.aimarkingsystem.agent.tool.AgentToolRegistry;
import com.marking.aimarkingsystem.agent.vo.AgentChatVO;
import com.marking.aimarkingsystem.agent.vo.AgentStepVO;
import com.marking.aimarkingsystem.common.exception.BusinessException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;

/**
 * 教师助手 Agent（方案 B）。
 *
 * 场景：教师在阅卷详情页问"这题为什么扣 3 分""帮我写段讲评"，
 * Agent 自己决定查答卷总览、查某道题、还是检索知识库，再基于真实数据回答。
 *
 * 会话与记忆：
 * - 短期记忆：Redis 保存最近对话，前端只传 sessionId，不再上传整段 history；
 * - 长期记忆：久远对话异步切片 + embedding，新提问时按相似度召回，
 *   并始终携带按"用户 + 答卷"聚合的会话摘要（含硬性约束）；
 * - 两者都由服务端在进入 Agent 前组装，Agent 本身只看到一份完整 prompt。
 *
 * 兼容：不传 sessionId 且传了 history 时按旧逻辑拼历史，避免旧前端直接报错。
 */
@Service
public class TeacherAssistantAgentService {

    /** 会话模式下的最近历史轮数；同时用于长期记忆的"保留窗口" */
    private static final int FALLBACK_HISTORY_TURNS = 5;

    /** 轨迹里的 Agent 类型 */
    private static final String AGENT_TYPE = "TEACHER_CHAT";

    private final ReActAgentExecutor executor;
    private final AgentToolRegistry toolRegistry;
    private final AgentTraceService traceService;
    private final AgentSessionService sessionService;
    private final AgentMemoryService memoryService;

    @Value("${agent.session.recent-turns:5}")
    private int recentTurns;

    public TeacherAssistantAgentService(ReActAgentExecutor executor,
                                        AgentToolRegistry toolRegistry,
                                        AgentTraceService traceService,
                                        AgentSessionService sessionService,
                                        AgentMemoryService memoryService) {
        this.executor = executor;
        this.toolRegistry = toolRegistry;
        this.traceService = traceService;
        this.sessionService = sessionService;
        this.memoryService = memoryService;
    }

    public AgentChatVO chat(AgentChatRequest request, String username) {
        String runNo = traceService.newRunNo("AC");
        AgentTraceContext trace = new AgentTraceContext(
                runNo, AGENT_TYPE, request.getAnswerId(), null, traceService);

        // 1. 会话：有 sessionId 校验归属，没有则自动新建（结果里带回给前端）
        AgentSessionService.SessionInfo session = StringUtils.hasText(request.getSessionId())
                ? sessionService.requireOwned(request.getSessionId(), username, request.getAnswerId())
                : sessionService.create(username, request.getAnswerId());
        String sessionId = session.sessionId();

        // 2. 双层记忆：长期记忆（摘要 + 相关切片）+ 短期记忆（Redis 最近几轮）
        AgentMemoryService.MemoryContext memory =
                memoryService.recall(username, request.getAnswerId(), request.getMessage());
        List<ChatMessage> recent = sessionService.recentMessages(sessionId, recentTurns);

        String systemPrompt = buildSystemPrompt(request.getAnswerId());
        String userPrompt = buildUserPrompt(request, recent, memory);
        try {
            AgentResult result = executor.run(username, systemPrompt, userPrompt, toolRegistry, trace, 1);

            // 3. 落短期记忆；达到阈值后异步归档为长期记忆
            sessionService.append(sessionId, ChatMessage.ROLE_USER, request.getMessage());
            sessionService.append(sessionId, ChatMessage.ROLE_ASSISTANT, result.answer());
            memoryService.maybeConsolidate(username, request.getAnswerId(), sessionId);

            AgentChatVO vo = new AgentChatVO();
            vo.setSessionId(sessionId);
            vo.setRunNo(runNo);
            vo.setReply(result.answer());
            vo.setMemoryUsed(!memory.isEmpty());
            List<AgentStepVO> steps = result.steps().stream().map(AgentStepVO::from).toList();
            vo.setSteps(steps);
            return vo;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException("AI 助教调用失败：" + e.getMessage());
        }
    }

    private String buildSystemPrompt(Long answerId) {
        return "你是一名面向高校教师的 AI 助教，可以通过 Function Calling 直接调用工具查询真实数据。\n"
                + "本次可用工具：\n" + toolRegistry.describe() + "\n"
                + "【强制约束】\n"
                + "1. 回答只能基于工具返回的数据，禁止使用模型自身记忆编造分数、题目、学生答案或评分点；\n"
                + "2. 整体性问题先调用 get_answer_overview；追问某道题调用 get_question_detail；\n"
                + "3. 需要评分规范、知识点讲解或讲评建议时调用 search_knowledge；\n"
                + "4. 工具没有返回相关信息时，直接回答“资料不足，无法判定”，不要猜；\n"
                + "5. 如果提供了【长期记忆】，其中的硬性约束与用户偏好必须遵守；\n"
                + "6. 当前答卷ID固定为 " + answerId + "，优先一次只调用一个工具，避免重复调用；\n"
                + "7. 信息足够时不要再调用工具，直接用中文给出最终回答：先结论后依据，控制在 300 字以内；\n"
                + "8. 最终回答是给教师看的自然语言，不要输出 JSON、不要输出 thought/action 字段。";
    }

    /**
     * 组装用户 Prompt：长期记忆 -> 短期记忆 -> 当前问题。
     * 顺序固定，便于模型区分"历史偏好""最近上下文""本次要回答的问题"。
     */
    private String buildUserPrompt(AgentChatRequest request,
                                   List<ChatMessage> recent,
                                   AgentMemoryService.MemoryContext memory) {
        StringBuilder sb = new StringBuilder();
        sb.append("当前答卷ID：").append(request.getAnswerId()).append("\n");

        String memoryBlock = memory == null ? "" : memory.render();
        if (StringUtils.hasText(memoryBlock)) {
            sb.append("\n").append(memoryBlock);
        }

        if (recent != null && !recent.isEmpty()) {
            sb.append("【短期记忆·最近对话】\n");
            for (ChatMessage message : recent) {
                String role = ChatMessage.ROLE_USER.equalsIgnoreCase(message.role()) ? "教师" : "助手";
                sb.append(role).append("：").append(shorten(message.content())).append("\n");
            }
            sb.append("\n");
        } else {
            appendLegacyHistory(sb, request.getHistory());
        }

        sb.append("教师最新问题：").append(request.getMessage());
        return sb.toString();
    }

    /** 兼容旧前端：没有会话时仍接受前端回传的 history */
    private void appendLegacyHistory(StringBuilder sb, List<AgentChatRequest.ChatTurn> history) {
        if (history == null || history.isEmpty()) {
            return;
        }
        sb.append("【历史对话（最近").append(FALLBACK_HISTORY_TURNS).append("轮）】\n");
        int start = Math.max(0, history.size() - FALLBACK_HISTORY_TURNS);
        for (int i = start; i < history.size(); i++) {
            AgentChatRequest.ChatTurn turn = history.get(i);
            if (turn == null || !StringUtils.hasText(turn.getContent())) {
                continue;
            }
            String role = "assistant".equalsIgnoreCase(turn.getRole()) ? "助手" : "教师";
            sb.append(role).append("：").append(shorten(turn.getContent())).append("\n");
        }
        sb.append("\n");
    }

    /** 单条历史过长时截断，避免某一条讲评把上下文占满 */
    private String shorten(String content) {
        final int maxLength = 500;
        if (content == null) {
            return "";
        }
        return content.length() <= maxLength ? content : content.substring(0, maxLength) + "...";
    }
}
