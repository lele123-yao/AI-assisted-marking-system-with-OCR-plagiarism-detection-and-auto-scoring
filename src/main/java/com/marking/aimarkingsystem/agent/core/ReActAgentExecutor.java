package com.marking.aimarkingsystem.agent.core;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.marking.aimarkingsystem.agent.tool.AgentToolRegistry;
import com.marking.aimarkingsystem.common.util.DeepSeekLlmUtil;
import com.marking.aimarkingsystem.common.util.DeepSeekLlmUtil.ToolCall;
import com.marking.aimarkingsystem.common.util.DeepSeekLlmUtil.ToolChatResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 基于原生 Function Calling 的 Agent 执行器。
 *
 * 循环：
 * 1. 带 tools 调用模型（tool_choice=auto）；
 * 2. 模型返回 tool_calls → 按 id/name/arguments 逐个执行本地工具；
 * 3. 把 assistant(tool_calls) 与 tool(tool_call_id + Observation) 原样追加进 messages；
 * 4. 模型不再调用工具、返回普通 content 时，作为最终答案收口。
 *
 * 与旧的"文本 JSON 协议"相比：
 * - 工具协议由 API 约束，模型不再输出 {"action":...} 文本，减少解析失败；
 * - 支持一轮返回多个 tool_calls（并行调用），逐个执行后统一回填；
 * - 收口时不再传 tools，模型只能输出 content，不依赖 tool_choice=none 的兼容性。
 *
 * 四道刹车保持不变：
 * 1. 最大轮次 agent.max-steps（默认 4），到点强制收口；
 * 2. 连续两轮调用完全相同的工具与参数 → 直接终止并强制回答；
 * 3. Observation 回填前截断到 4000 字符，防止一份长答卷撑爆上下文；
 * 4. 降级文案/空响应有兜底，保证接口一定返回可展示结果。
 */
@Component
public class ReActAgentExecutor {

    private static final Logger log = LoggerFactory.getLogger(ReActAgentExecutor.class);

    /** 观察结果回填到 messages 时的最大长度，防止一次工具返回撑爆上下文 */
    private static final int MAX_OBSERVATION_LENGTH = 4000;

    /** 模型既没有 content 也没有 tool_calls 时的兜底回答 */
    private static final String EMPTY_RESPONSE_ANSWER =
            "抱歉，AI 返回的内容格式异常，本次已终止。请重试或换一种问法。";

    private final DeepSeekLlmUtil llmUtil;

    @Value("${agent.max-steps:4}")
    private int maxSteps;

    public ReActAgentExecutor(DeepSeekLlmUtil llmUtil) {
        this.llmUtil = llmUtil;
    }

    /** 不带轨迹的运行，保留给不需要审计的调用方 */
    public AgentResult run(String username,
                           String systemPrompt,
                           String userPrompt,
                           AgentToolRegistry registry) {
        return run(username, systemPrompt, userPrompt, registry, null, 1);
    }

    /**
     * 执行一次 Agent 任务。
     *
     * @param username     当前登录用户名（BYOK：用本人 Key）
     * @param systemPrompt 角色与约束（工具清单由 tools 参数直接提供给模型）
     * @param userPrompt   任务描述
     * @param registry     本次可用的工具集合
     * @param trace        轨迹上下文，可为 null；不为 null 时逐步落库
     * @param attempt      第几次尝试：1 为初评，2/3 为 Checker 打回后的修正
     */
    public AgentResult run(String username,
                           String systemPrompt,
                           String userPrompt,
                           AgentToolRegistry registry,
                           AgentTraceContext trace,
                           int attempt) {
        long start = System.currentTimeMillis();
        List<AgentStep> steps = new ArrayList<>();
        List<Map<String, Object>> messages = new ArrayList<>();
        if (StringUtils.hasText(systemPrompt)) {
            messages.add(message("system", systemPrompt));
        }
        messages.add(message("user", userPrompt));

        JSONArray tools = registry.toolDefinitions();
        String lastRoundSignature = null;

        for (int round = 1; round <= maxSteps; round++) {
            ToolChatResponse response = llmUtil.chatWithTools(username, messages, tools);

            if (isDegraded(response)) {
                log.warn("Agent 调用被限流/熔断降级: attempt={}, round={}", attempt, round);
                return finish(response.content(), steps, trace, attempt, start, false);
            }

            // 没有工具调用：content 即最终答案
            if (!response.hasToolCalls()) {
                String answer = StringUtils.hasText(response.content())
                        ? response.content().trim()
                        : EMPTY_RESPONSE_ANSWER;
                return finish(answer, steps, trace, attempt, start,
                        !EMPTY_RESPONSE_ANSWER.equals(answer));
            }

            // 关键：把 assistant 的 tool_calls 原样回填，否则下一轮模型会丢失"自己调过什么"
            String thought = response.content() == null ? "" : response.content();
            Map<String, Object> assistant = new LinkedHashMap<>();
            assistant.put("role", "assistant");
            assistant.put("content", thought);
            assistant.put("tool_calls", response.rawToolCalls());
            messages.add(assistant);

            String roundSignature = signature(response.toolCalls());
            if (roundSignature.equals(lastRoundSignature)) {
                log.warn("Agent 连续两轮调用相同工具与参数，终止循环: signature={}",
                        truncate(roundSignature, 500));
                messages.add(message("user",
                        "检测到你连续两轮调用同一工具且参数相同，工具循环已终止。"
                                + "请立即基于已有信息给出最终回答，不要再调用工具。"));
                return forceFinal(username, messages, steps, trace, attempt, start, false);
            }
            lastRoundSignature = roundSignature;

            for (ToolCall call : response.toolCalls()) {
                JSONObject input = parseArguments(call.arguments());
                String observation;
                if (input == null) {
                    observation = "参数错误：arguments 不是合法 JSON，请按工具参数 Schema 重新调用。原始参数："
                            + truncate(call.arguments(), 500);
                } else {
                    observation = registry.execute(call.name(), input);
                }
                String inputText = input == null ? call.arguments() : input.toString();
                AgentStep step = new AgentStep(round, truncate(thought, 500), call.name(), inputText,
                        truncate(observation, MAX_OBSERVATION_LENGTH));
                steps.add(step);
                if (trace != null) {
                    trace.step(attempt, round, step);
                }
                log.info("Agent 第{}轮工具调用: tool={}, observation.len={}",
                        round, call.name(), observation.length());

                Map<String, Object> toolMessage = new LinkedHashMap<>();
                toolMessage.put("role", "tool");
                toolMessage.put("tool_call_id", call.id());
                toolMessage.put("content", truncate(observation, MAX_OBSERVATION_LENGTH));
                messages.add(toolMessage);
            }
        }

        // 达到最大轮次：追加一条指令，并在不带 tools 的请求里强制收口
        messages.add(message("user",
                "已达到最大工具调用轮次，请直接基于已有信息给出最终回答，不要再调用工具。"));
        return forceFinal(username, messages, steps, trace, attempt, start, true);
    }

    // ==================== 收口 ====================

    /**
     * 强制收口：不传 tools 再调一次模型，模型没有工具可调，只能返回 content。
     *
     * 比 tool_choice=none 更兼容——部分 OpenAI 兼容服务商并不支持该取值。
     */
    private AgentResult forceFinal(String username, List<Map<String, Object>> messages,
                                   List<AgentStep> steps, AgentTraceContext trace,
                                   int attempt, long start, boolean success) {
        ToolChatResponse response = llmUtil.chatWithTools(username, messages, null);
        String answer = response.content();
        if (isDegraded(response)) {
            answer = DeepSeekLlmUtil.DEGRADE_NOTICE;
            success = false;
        }
        if (!StringUtils.hasText(answer)) {
            answer = EMPTY_RESPONSE_ANSWER;
            success = false;
        }
        return finish(answer.trim(), steps, trace, attempt, start, success);
    }

    private AgentResult finish(String answer, List<AgentStep> steps, AgentTraceContext trace,
                               int attempt, long start, boolean success) {
        if (trace != null) {
            trace.finish(attempt, answer, success, System.currentTimeMillis() - start);
        }
        return new AgentResult(answer, steps);
    }

    // ==================== 工具参数与循环保护 ====================

    /** tool_calls 的 arguments 是 JSON 字符串；解析失败返回 null，由调用方回喂错误信息让模型自纠 */
    private JSONObject parseArguments(String arguments) {
        if (!StringUtils.hasText(arguments)) {
            return new JSONObject();
        }
        try {
            return JSONUtil.parseObj(arguments);
        } catch (Exception e) {
            log.warn("Agent 工具参数不是合法 JSON: {}", truncate(arguments, 500));
            return null;
        }
    }

    /** 一轮内所有工具调用的指纹，用于识别"原地打转" */
    private String signature(List<ToolCall> calls) {
        StringBuilder sb = new StringBuilder();
        for (ToolCall call : calls) {
            if (sb.length() > 0) {
                sb.append(';');
            }
            sb.append(call.name()).append('|').append(call.arguments());
        }
        return sb.toString();
    }

    private boolean isDegraded(ToolChatResponse response) {
        return !response.hasToolCalls()
                && DeepSeekLlmUtil.isDegradeNotice(response.content());
    }

    private Map<String, Object> message(String role, String content) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", role);
        message.put("content", content);
        return message;
    }

    private String truncate(String text, int maxLength) {
        if (text == null || text.length() <= maxLength) {
            return text;
        }
        return text.substring(0, maxLength) + "...(已截断)";
    }
}
