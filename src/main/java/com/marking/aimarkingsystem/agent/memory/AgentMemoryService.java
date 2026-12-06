package com.marking.aimarkingsystem.agent.memory;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.marking.aimarkingsystem.agent.embedding.EmbeddingClient;
import com.marking.aimarkingsystem.agent.entity.AgentMemoryChunk;
import com.marking.aimarkingsystem.agent.entity.AgentSessionSummary;
import com.marking.aimarkingsystem.agent.mapper.AgentMemoryChunkMapper;
import com.marking.aimarkingsystem.agent.mapper.AgentSessionSummaryMapper;
import com.marking.aimarkingsystem.agent.session.AgentSessionService;
import com.marking.aimarkingsystem.agent.session.ChatMessage;
import com.marking.aimarkingsystem.common.util.DeepSeekLlmUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 长期记忆服务：把久远对话异步归档为"语义切片 + 会话摘要"，供后续提问召回。
 *
 * 完整链路：
 * 1. 触发判断（阈值保护）：消息数、距上次归档的增量、文本长度任一不达标就不调用模型；
 * 2. 取久远对话：保留最近 N 轮在 Redis 短期记忆里，只归档更早的部分；
 * 3. 语义切片：SemanticChunker 按轮 + 句切分，目标 300 字、上限 500 字、相邻重叠 1 句；
 * 4. embedding：逐片调用 EmbeddingClient；未配置时切片照存（embedding 为空），召回降级关键词；
 * 5. 全局摘要：把"旧摘要 + 新对话"合并压缩，强制输出结构化硬约束，按用户+答卷覆盖更新；
 * 6. 更新水位线：记录已归档到的消息序号，避免同一批内容重复 embedding。
 *
 * 召回范围按 (username, answerId) 隔离：同一教师换会话仍能记住偏好，
 * 但不会把别的试卷、别的老师的记忆混进来。
 */
@Service
public class AgentMemoryService {

    private static final Logger log = LoggerFactory.getLogger(AgentMemoryService.class);

    /** 召回时最多扫描的历史切片数，防止长期使用后全表扫描 */
    private static final int MAX_RECALL_CANDIDATES = 200;

    /** 送进摘要模型的对话文本上限 */
    private static final int MAX_SUMMARY_INPUT = 6000;

    /** 摘要正文上限 */
    private static final int MAX_SUMMARY_LENGTH = 1200;

    /** 关键词降级召回的最低分，过滤只命中一个通用词的噪声 */
    private static final double MIN_KEYWORD_SCORE = 0.05;

    private static final Pattern TOKEN_PATTERN =
            Pattern.compile("[\\u4e00-\\u9fa5]+|[a-zA-Z0-9]+");

    private static final String SUMMARY_SYSTEM_PROMPT =
            "你是一名会话记忆压缩器，负责把教师与 AI 助教的历史对话压缩成可长期复用的记忆。"
                    + "重点提取并保留用户的硬性约束：偏好、核心需求、关键条件、待办事项。"
                    + "只输出一个 JSON 对象，不要 markdown、不要解释，格式如下：\n"
                    + "{\"summary\":\"一段 200 字以内的中文摘要\","
                    + "\"preferences\":[\"用户偏好\"],"
                    + "\"hardConstraints\":[\"必须遵守的约束\"],"
                    + "\"coreNeeds\":[\"核心需求\"],"
                    + "\"keyConditions\":[\"关键条件，如课程/试卷/题型\"],"
                    + "\"pending\":[\"尚未完成的事项\"]}\n"
                    + "没有的字段返回空数组；严禁编造对话中没有的信息。";

    private final SemanticChunker chunker;
    private final EmbeddingClient embeddingClient;
    private final AgentMemoryChunkMapper chunkMapper;
    private final AgentSessionSummaryMapper summaryMapper;
    private final AgentSessionService sessionService;
    private final DeepSeekLlmUtil llmUtil;
    private final ThreadPoolTaskExecutor memoryExecutor;

    @Value("${agent.session.recent-turns:5}")
    private int recentTurns;

    @Value("${agent.memory.min-messages:10}")
    private int minMessages;

    @Value("${agent.memory.consolidate-gap:6}")
    private int consolidateGap;

    @Value("${agent.memory.min-chars:200}")
    private int minChars;

    @Value("${agent.memory.recall-top-k:3}")
    private int recallTopK;

    @Value("${agent.memory.min-similarity:0.2}")
    private double minSimilarity;

    public AgentMemoryService(SemanticChunker chunker,
                              EmbeddingClient embeddingClient,
                              AgentMemoryChunkMapper chunkMapper,
                              AgentSessionSummaryMapper summaryMapper,
                              AgentSessionService sessionService,
                              DeepSeekLlmUtil llmUtil,
                              @Qualifier("agentMemoryExecutor") ThreadPoolTaskExecutor memoryExecutor) {
        this.chunker = chunker;
        this.embeddingClient = embeddingClient;
        this.chunkMapper = chunkMapper;
        this.summaryMapper = summaryMapper;
        this.sessionService = sessionService;
        this.llmUtil = llmUtil;
        this.memoryExecutor = memoryExecutor;
    }

    // ==================== 召回 ====================

    /**
     * 召回与当前问题相关的长期记忆。
     *
     * 摘要无条件携带（成本低、包含硬约束）；切片按 embedding 余弦 TopK 召回，
     * embedding 不可用时退化为中文二元组关键词打分，保证功能不挂。
     */
    public MemoryContext recall(String username, Long answerId, String query) {
        if (!StringUtils.hasText(username) || answerId == null) {
            return MemoryContext.empty();
        }
        try {
            String summaryText = renderSummary(loadSummary(username, answerId));
            List<String> chunks = recallChunks(username, answerId, query);
            return new MemoryContext(summaryText, chunks);
        } catch (Exception e) {
            // 记忆表未初始化/数据库异常时不影响主对话
            log.warn("长期记忆召回失败，已降级为仅短期记忆: {}", e.getMessage());
            return MemoryContext.empty();
        }
    }

    private List<String> recallChunks(String username, Long answerId, String query) {
        if (!StringUtils.hasText(query)) {
            return List.of();
        }
        List<AgentMemoryChunk> candidates = chunkMapper.selectList(
                Wrappers.<AgentMemoryChunk>lambdaQuery()
                        .eq(AgentMemoryChunk::getUsername, username)
                        .eq(AgentMemoryChunk::getAnswerId, answerId)
                        .orderByDesc(AgentMemoryChunk::getId)
                        .last("LIMIT " + MAX_RECALL_CANDIDATES));
        if (candidates.isEmpty()) {
            return List.of();
        }

        float[] queryVector = null;
        if (embeddingClient.available()) {
            try {
                queryVector = embeddingClient.embed(query);
            } catch (Exception e) {
                log.warn("查询向量生成失败，长期记忆降级为关键词召回: {}", e.getMessage());
            }
        }

        List<ScoredChunk> scored = new ArrayList<>();
        for (AgentMemoryChunk chunk : candidates) {
            double score;
            if (queryVector != null) {
                float[] stored = parseVector(chunk.getEmbedding());
                if (stored.length != queryVector.length) {
                    continue;
                }
                score = cosine(queryVector, stored);
                if (score < minSimilarity) {
                    continue;
                }
            } else {
                score = keywordScore(query, chunk.getChunkText());
                if (score < MIN_KEYWORD_SCORE) {
                    continue;
                }
            }
            scored.add(new ScoredChunk(chunk.getChunkText(), score));
        }
        scored.sort(Comparator.comparingDouble(ScoredChunk::score).reversed());
        return scored.stream().limit(recallTopK).map(ScoredChunk::text).toList();
    }

    private AgentSessionSummary loadSummary(String username, Long answerId) {
        return summaryMapper.selectOne(Wrappers.<AgentSessionSummary>lambdaQuery()
                .eq(AgentSessionSummary::getUsername, username)
                .eq(AgentSessionSummary::getAnswerId, answerId)
                .last("LIMIT 1"));
    }

    /** 摘要 + 结构化约束渲染成一段可读文本，直接拼进 prompt */
    private String renderSummary(AgentSessionSummary summary) {
        if (summary == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        if (StringUtils.hasText(summary.getSummary())) {
            sb.append(summary.getSummary().trim());
        }
        JSONObject constraints = parseObject(summary.getConstraintsJson());
        if (constraints != null) {
            appendList(sb, constraints, "preferences", "偏好");
            appendList(sb, constraints, "hardConstraints", "硬约束");
            appendList(sb, constraints, "coreNeeds", "核心需求");
            appendList(sb, constraints, "keyConditions", "关键条件");
            appendList(sb, constraints, "pending", "待办");
        }
        String text = sb.toString().trim();
        return StringUtils.hasText(text) ? truncate(text, MAX_SUMMARY_LENGTH) : null;
    }

    private void appendList(StringBuilder sb, JSONObject object, String key, String label) {
        JSONArray array = object.getJSONArray(key);
        if (array == null || array.isEmpty()) {
            return;
        }
        List<String> values = new ArrayList<>();
        for (int i = 0; i < array.size(); i++) {
            String value = array.getStr(i);
            if (StringUtils.hasText(value)) {
                values.add(value.trim());
            }
        }
        if (!values.isEmpty()) {
            sb.append("\n- ").append(label).append("：").append(String.join("；", values));
        }
    }

    // ==================== 归档 ====================

    /**
     * 阈值判断：达标才提交异步归档。
     *
     * 三重保护避免浪费 token/embedding：
     * 1. 消息总数不足不归档；
     * 2. 距离上次归档的增量不足不归档；
     * 3. 待归档文本太短（如只有"好的""谢谢"）不归档。
     */
    public void maybeConsolidate(String username, Long answerId, String sessionId) {
        if (!StringUtils.hasText(sessionId) || answerId == null) {
            return;
        }
        try {
            long maxSeq = sessionService.maxSeq(sessionId);
            if (maxSeq < minMessages) {
                return;
            }
            long watermark = sessionService.consolidatedSeq(sessionId);
            // 最近 recentTurns 轮继续留在短期记忆，只归档更早的消息
            long cutoffSeq = maxSeq - (long) recentTurns * 2;
            if (cutoffSeq <= watermark) {
                return;
            }
            List<ChatMessage> pending = sessionService.messagesBetween(sessionId, watermark, cutoffSeq);
            if (pending.size() < consolidateGap) {
                return;
            }
            int chars = pending.stream().mapToInt(message -> message.content().length()).sum();
            if (chars < minChars) {
                return;
            }
            memoryExecutor.execute(() -> consolidate(username, answerId, sessionId, cutoffSeq));
        } catch (Exception e) {
            log.warn("提交长期记忆归档失败（不影响当轮对话）: sessionId={}, err={}",
                    sessionId, e.getMessage());
        }
    }

    /** 异步归档：切片 -> embedding -> 摘要 -> 推进水位线 */
    private void consolidate(String username, Long answerId, String sessionId, long cutoffSeq) {
        if (!sessionService.tryLock(sessionId)) {
            return;
        }
        try {
            long watermark = sessionService.consolidatedSeq(sessionId);
            List<ChatMessage> pending = sessionService.messagesBetween(sessionId, watermark, cutoffSeq);
            if (pending.isEmpty()) {
                return;
            }

            List<SemanticChunker.TextChunk> chunks = chunker.chunk(pending);
            if (chunks.isEmpty()) {
                sessionService.markConsolidated(sessionId, cutoffSeq);
                return;
            }

            int startIndex = Math.toIntExact(chunkMapper.selectCount(
                    Wrappers.<AgentMemoryChunk>lambdaQuery()
                            .eq(AgentMemoryChunk::getSessionId, sessionId)));
            for (int i = 0; i < chunks.size(); i++) {
                SemanticChunker.TextChunk chunk = chunks.get(i);
                AgentMemoryChunk entity = new AgentMemoryChunk();
                entity.setSessionId(sessionId);
                entity.setUsername(username);
                entity.setAnswerId(answerId);
                entity.setChunkIndex(startIndex + i);
                entity.setStartSeq(chunk.startSeq());
                entity.setEndSeq(chunk.endSeq());
                entity.setChunkText(chunk.text());
                entity.setHardSplit(chunk.hardSplit() ? 1 : 0);
                embed(entity, chunk.text());
                chunkMapper.insert(entity);
            }

            updateSummary(username, answerId, sessionId, pending);
            sessionService.markConsolidated(sessionId, cutoffSeq);
            log.info("长期记忆归档完成: sessionId={}, chunks={}, messages={}",
                    sessionId, chunks.size(), pending.size());
        } catch (Exception e) {
            log.error("长期记忆归档失败（水位线不推进，下次会重试）: sessionId={}", sessionId, e);
        } finally {
            sessionService.unlock(sessionId);
        }
    }

    private void embed(AgentMemoryChunk entity, String text) {
        if (!embeddingClient.available()) {
            return;
        }
        try {
            entity.setEmbedding(toJson(embeddingClient.embed(text)));
            entity.setModel(embeddingClient.model());
        } catch (Exception e) {
            // 单条失败不影响其他切片，后续召回会按关键词降级处理
            log.warn("记忆切片 embedding 失败: {}", e.getMessage());
        }
    }

    /**
     * 更新会话全局摘要：旧摘要 + 新对话一起压缩，硬约束不会因会话切换丢失。
     * 模型调用失败时保留旧摘要，不覆盖。
     */
    private void updateSummary(String username, Long answerId, String sessionId,
                               List<ChatMessage> pending) {
        AgentSessionSummary existing = loadSummary(username, answerId);
        String oldSummary = existing == null ? "无" : truncate(
                existing.getSummary() == null ? "无" : existing.getSummary(), MAX_SUMMARY_LENGTH);
        String dialog = truncate(renderMessages(pending), MAX_SUMMARY_INPUT);

        String prompt = "【已有摘要】\n" + oldSummary
                + "\n\n【新增对话】\n" + dialog
                + "\n\n请合并已有摘要与新增对话，输出更新后的记忆 JSON，硬性约束不得丢失。";

        String summaryText = null;
        String constraintsJson = existing == null ? null : existing.getConstraintsJson();
        try {
            String raw = llmUtil.chatAs(username, SUMMARY_SYSTEM_PROMPT, prompt);
            JSONObject json = extractJson(raw);
            if (json != null) {
                summaryText = json.getStr("summary");
                constraintsJson = json.toString();
            } else if (StringUtils.hasText(raw)) {
                summaryText = truncate(raw.trim(), MAX_SUMMARY_LENGTH);
            }
        } catch (Exception e) {
            log.warn("会话摘要生成失败，保留旧摘要: sessionId={}, err={}", sessionId, e.getMessage());
        }
        if (!StringUtils.hasText(summaryText)) {
            return;
        }

        int totalCount = (existing == null || existing.getMessageCount() == null
                ? 0 : existing.getMessageCount()) + pending.size();
        if (existing == null) {
            AgentSessionSummary record = new AgentSessionSummary();
            record.setSessionId(sessionId);
            record.setUsername(username);
            record.setAnswerId(answerId);
            record.setSummary(summaryText);
            record.setConstraintsJson(constraintsJson);
            record.setMessageCount(totalCount);
            summaryMapper.insert(record);
            return;
        }
        existing.setSessionId(sessionId);
        existing.setSummary(summaryText);
        existing.setConstraintsJson(constraintsJson);
        existing.setMessageCount(totalCount);
        summaryMapper.updateById(existing);
    }

    private String renderMessages(List<ChatMessage> messages) {
        StringBuilder sb = new StringBuilder();
        for (ChatMessage message : messages) {
            String role = ChatMessage.ROLE_USER.equalsIgnoreCase(message.role()) ? "教师" : "助手";
            sb.append(role).append("：").append(message.content()).append("\n");
        }
        return sb.toString();
    }

    private JSONObject extractJson(String raw) {
        if (!StringUtils.hasText(raw)) {
            return null;
        }
        String text = raw.replace("```json", "").replace("```", "").trim();
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        try {
            return JSONUtil.parseObj(text.substring(start, end + 1));
        } catch (Exception e) {
            return null;
        }
    }

    private JSONObject parseObject(String json) {
        if (!StringUtils.hasText(json)) {
            return null;
        }
        try {
            return JSONUtil.parseObj(json);
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== 向量与关键词工具 ====================

    private String toJson(float[] vector) {
        JSONArray array = new JSONArray();
        for (float value : vector) {
            array.add(value);
        }
        return array.toString();
    }

    private float[] parseVector(String json) {
        if (!StringUtils.hasText(json)) {
            return new float[0];
        }
        try {
            JSONArray array = JSONUtil.parseArray(json);
            float[] vector = new float[array.size()];
            for (int i = 0; i < array.size(); i++) {
                vector[i] = array.getFloat(i, 0f);
            }
            return vector;
        } catch (Exception e) {
            return new float[0];
        }
    }

    private double cosine(float[] left, float[] right) {
        double dot = 0;
        double leftNorm = 0;
        double rightNorm = 0;
        for (int i = 0; i < left.length; i++) {
            dot += left[i] * right[i];
            leftNorm += left[i] * left[i];
            rightNorm += right[i] * right[i];
        }
        if (leftNorm == 0 || rightNorm == 0) {
            return 0;
        }
        return dot / (Math.sqrt(leftNorm) * Math.sqrt(rightNorm));
    }

    /** embedding 未配置时的降级召回：中文二元组命中率 */
    private double keywordScore(String query, String text) {
        Set<String> queryTokens = tokens(query);
        Set<String> textTokens = tokens(text);
        if (queryTokens.isEmpty() || textTokens.isEmpty()) {
            return 0;
        }
        int hit = 0;
        for (String token : queryTokens) {
            if (textTokens.contains(token)) {
                hit++;
            }
        }
        return (double) hit / Math.sqrt(textTokens.size());
    }

    private Set<String> tokens(String text) {
        Set<String> tokens = new HashSet<>();
        if (!StringUtils.hasText(text)) {
            return tokens;
        }
        Matcher matcher = TOKEN_PATTERN.matcher(text.toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            String piece = matcher.group();
            if (piece.charAt(0) >= '\u4e00' && piece.charAt(0) <= '\u9fa5') {
                if (piece.length() == 1) {
                    tokens.add(piece);
                } else {
                    for (int i = 0; i + 1 < piece.length(); i++) {
                        tokens.add(piece.substring(i, i + 2));
                    }
                }
            } else if (piece.length() > 1) {
                tokens.add(piece);
            }
        }
        return tokens;
    }

    private String truncate(String text, int limit) {
        if (text == null) {
            return null;
        }
        return text.length() <= limit ? text : text.substring(0, limit) + "…";
    }

    /** 召回结果：摘要 + 相关历史切片 */
    public record MemoryContext(String summary, List<String> chunks) {

        public static MemoryContext empty() {
            return new MemoryContext(null, List.of());
        }

        public boolean isEmpty() {
            return !StringUtils.hasText(summary) && (chunks == null || chunks.isEmpty());
        }

        /** 渲染成 prompt 中的长期记忆段；为空返回空字符串 */
        public String render() {
            StringBuilder sb = new StringBuilder();
            if (StringUtils.hasText(summary)) {
                sb.append("【长期记忆·会话摘要】\n").append(summary.trim()).append("\n\n");
            }
            if (chunks != null && !chunks.isEmpty()) {
                sb.append("【长期记忆·相关历史】\n");
                for (int i = 0; i < chunks.size(); i++) {
                    sb.append("- [").append(i + 1).append("] ")
                            .append(chunks.get(i).trim()).append("\n");
                }
                sb.append("\n");
            }
            return sb.toString();
        }
    }

    private record ScoredChunk(String text, double score) {
    }
}
