package com.marking.aimarkingsystem.agent.memory;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.marking.aimarkingsystem.agent.session.ChatMessage;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 语义切片器：把久远对话切成"语义自洽"的 chunk，供 embedding 与长期记忆召回。
 *
 * 切片策略（面试可逐条讲）：
 * 1. 一级边界用"对话轮"：用户提问 + 助手回答视为一轮，优先整轮不拆；
 * 2. 轮内按句子切：只在句末标点（。！？；!?;）或换行处断开，绝不在半句话处切；
 * 3. 贪心合并到目标长度（默认 300 字），硬上限 500 字；
 * 4. 相邻 chunk 重叠 1 句，避免"结论在上一块末尾、论据在下一块开头"被切断；
 * 5. 超长单句兜底：先按次级标点（，、：）切分句，仍超长才硬切并标记 hardSplit；
 * 6. 结构化内容（JSON/逐题明细）先抽白名单字段再参与切片，剔除长文本与冗余字段。
 *
 * 为什么不用固定窗口：固定字数必然从句子中间截断，embedding 语义会被破坏；
 * 按句切 + 按长度合并，每块都是完整语义单元，召回质量更稳定。
 */
@Component
public class SemanticChunker {

    /** 单个会话一次最多归档的切片数，防止异常数据导致 embedding 调用爆炸 */
    private static final int MAX_CHUNKS = 50;

    /** 结构化内容的压缩上限 */
    private static final int MAX_STRUCTURED_LENGTH = 600;

    /** 结构化数组最多保留前 N 条 */
    private static final int MAX_JSON_ITEMS = 20;

    /** 结构化字段值超过该长度直接丢弃（多为原始答案/长文本） */
    private static final int MAX_FIELD_VALUE_LENGTH = 120;

    /** 单条结构化记录最多保留的字段数 */
    private static final int MAX_FIELDS_PER_ITEM = 12;

    /** 重叠句过长时截断，避免重叠把 chunk 体积放大 */
    private static final int MAX_OVERLAP_LENGTH = 150;

    private static final Pattern SENTENCE_SPLIT = Pattern.compile("(?<=[。！？；!?;])|\\r?\\n+");
    private static final Pattern CLAUSE_SPLIT = Pattern.compile("(?<=[，、：,])");

    /** 结构化内容只保留事实类字段，长文本字段不进入记忆，避免稀释向量 */
    private static final Set<String> KEY_FIELDS = Set.of(
            "questionId", "questionNo", "questionType", "score", "aiScore", "finalScore",
            "fullScore", "comment", "knowledgeName", "knowledge", "studentNo", "studentName",
            "studentClass", "className", "reason", "error", "message", "tool",
            "paperId", "answerId", "title", "status");

    /** 目标块长度 */
    @Value("${agent.memory.chunk-target:300}")
    private int targetLength;

    /** 块长度硬上限 */
    @Value("${agent.memory.chunk-max:500}")
    private int maxLength;

    /**
     * 主入口：按时间正序的原始消息 → 语义切片。
     *
     * @return 切片列表；入参为空或全是空白内容时返回空列表
     */
    public List<TextChunk> chunk(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return List.of();
        }

        List<RawChunk> raws = new ArrayList<>();
        StringBuilder buffer = new StringBuilder();
        long startSeq = -1;
        long endSeq = -1;
        boolean hardSplit = false;

        for (Turn turn : toTurns(messages)) {
            for (Sentence sentence : toSentences(turn)) {
                // 放不下就先封口，保证硬上限
                if (buffer.length() > 0 && buffer.length() + sentence.text().length() > maxLength) {
                    raws.add(new RawChunk(buffer.toString(), startSeq, endSeq, hardSplit));
                    buffer.setLength(0);
                    startSeq = -1;
                    endSeq = -1;
                    hardSplit = false;
                }
                if (startSeq < 0) {
                    startSeq = sentence.seq();
                }
                endSeq = sentence.seq();
                buffer.append(sentence.text());
                hardSplit |= sentence.hard();

                // 达到目标长度就切，不必等到硬上限
                if (buffer.length() >= targetLength) {
                    raws.add(new RawChunk(buffer.toString(), startSeq, endSeq, hardSplit));
                    buffer.setLength(0);
                    startSeq = -1;
                    endSeq = -1;
                    hardSplit = false;
                }
            }
        }
        if (buffer.length() > 0) {
            raws.add(new RawChunk(buffer.toString(), startSeq, endSeq, hardSplit));
        }

        // 相邻块重叠 1 句：只影响文本，不改变覆盖范围
        List<TextChunk> chunks = new ArrayList<>(raws.size());
        String overlap = null;
        for (RawChunk raw : raws) {
            String text = overlap == null ? raw.text() : overlap + raw.text();
            chunks.add(new TextChunk(text, raw.startSeq(), raw.endSeq(), raw.hardSplit()));
            overlap = lastSentence(raw.text());
            if (chunks.size() >= MAX_CHUNKS) {
                break;
            }
        }
        return chunks;
    }

    // ==================== 轮 / 句 ====================

    /** 用户提问开启新的一轮，助手回答并入当前轮；没有用户消息时助手消息自成一轮 */
    private List<Turn> toTurns(List<ChatMessage> messages) {
        List<Turn> turns = new ArrayList<>();
        StringBuilder buffer = new StringBuilder();
        long startSeq = -1;
        long endSeq = -1;

        for (ChatMessage message : messages) {
            if (message == null || !StringUtils.hasText(message.content())) {
                continue;
            }
            String text = normalize(message.content());
            if (!StringUtils.hasText(text)) {
                continue;
            }
            boolean user = ChatMessage.ROLE_USER.equalsIgnoreCase(message.role());
            if (user && buffer.length() > 0) {
                turns.add(new Turn(buffer.toString(), startSeq, endSeq));
                buffer.setLength(0);
                startSeq = -1;
            }
            if (startSeq < 0) {
                startSeq = message.seq();
            }
            endSeq = message.seq();
            buffer.append(user ? "教师：" : "助手：").append(text.trim()).append("\n");
        }
        if (buffer.length() > 0) {
            turns.add(new Turn(buffer.toString(), startSeq, endSeq));
        }
        return turns;
    }

    /** 轮内按句切分；超长单句先切分句，仍超长才硬切 */
    private List<Sentence> toSentences(Turn turn) {
        List<Sentence> sentences = new ArrayList<>();
        for (String piece : SENTENCE_SPLIT.split(turn.text())) {
            String sentence = piece.trim();
            if (!sentence.isEmpty()) {
                addSentence(sentences, sentence, turn.startSeq());
            }
        }
        return sentences;
    }

    private void addSentence(List<Sentence> sentences, String sentence, long seq) {
        if (sentence.length() <= maxLength) {
            sentences.add(new Sentence(sentence, seq, false));
            return;
        }

        // 超长单句：先按次级标点切 clauses，再合并到上限
        List<String> clauses = new ArrayList<>();
        StringBuilder buffer = new StringBuilder();
        for (String part : CLAUSE_SPLIT.split(sentence)) {
            if (part.isEmpty()) {
                continue;
            }
            if (buffer.length() > 0 && buffer.length() + part.length() > maxLength) {
                clauses.add(buffer.toString());
                buffer.setLength(0);
            }
            buffer.append(part);
        }
        if (buffer.length() > 0) {
            clauses.add(buffer.toString());
        }

        // 连次级标点都没有：只能硬切，并标记 hardSplit
        for (String clause : clauses) {
            String text = clause;
            while (text.length() > maxLength) {
                sentences.add(new Sentence(text.substring(0, maxLength), seq, true));
                text = text.substring(maxLength);
            }
            if (!text.isEmpty()) {
                sentences.add(new Sentence(text, seq, false));
            }
        }
    }

    /** 取最后一句作为下一块的重叠内容；过长时截断，避免把块撑大 */
    private String lastSentence(String text) {
        String last = "";
        for (String piece : SENTENCE_SPLIT.split(text)) {
            if (StringUtils.hasText(piece)) {
                last = piece.trim();
            }
        }
        if (last.length() > MAX_OVERLAP_LENGTH) {
            return "…" + last.substring(last.length() - MAX_OVERLAP_LENGTH);
        }
        return last;
    }

    // ==================== 结构化内容 ====================

    /**
     * 归一化文本；若整条消息是 JSON，则压缩成"关键字段"文本。
     * 这样逐题明细、工具返回这类结构化内容不会把长文本直接塞进向量。
     */
    private String normalize(String content) {
        String text = content.trim();
        String jsonLike = text.replace("```json", "").replace("```", "").trim();
        if (jsonLike.startsWith("{") || jsonLike.startsWith("[")) {
            String compact = compactStructured(jsonLike);
            if (compact != null) {
                return compact;
            }
        }
        return text;
    }

    private String compactStructured(String json) {
        try {
            if (json.startsWith("[")) {
                JSONArray array = JSONUtil.parseArray(json);
                StringBuilder sb = new StringBuilder("结构化记录").append(array.size()).append("条：");
                int limit = Math.min(array.size(), MAX_JSON_ITEMS);
                for (int i = 0; i < limit; i++) {
                    Object item = array.get(i);
                    if (item instanceof JSONObject object) {
                        String fields = joinKeyFields(object);
                        if (StringUtils.hasText(fields)) {
                            sb.append(" [").append(i + 1).append("] ").append(fields).append("；");
                        }
                    }
                }
                return sb.length() > 20 ? cut(sb.toString(), MAX_STRUCTURED_LENGTH) : null;
            }
            String fields = joinKeyFields(JSONUtil.parseObj(json));
            return StringUtils.hasText(fields) ? cut("结构化信息：" + fields, MAX_STRUCTURED_LENGTH) : null;
        } catch (Exception e) {
            // 不是合法 JSON：按普通文本处理，交给句子切分
            return null;
        }
    }

    private String joinKeyFields(JSONObject object) {
        StringBuilder sb = new StringBuilder();
        int count = 0;
        for (String key : object.keySet()) {
            if (count >= MAX_FIELDS_PER_ITEM || !KEY_FIELDS.contains(key)) {
                continue;
            }
            Object value = object.get(key);
            if (value == null) {
                continue;
            }
            String text = String.valueOf(value).trim();
            if (text.isEmpty() || text.length() > MAX_FIELD_VALUE_LENGTH) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append(key).append("=").append(text);
            count++;
        }
        return sb.toString();
    }

    private String cut(String text, int limit) {
        return text.length() <= limit ? text : text.substring(0, limit) + "…";
    }

    // ==================== 内部结构 ====================

    /** 对外输出的切片 */
    public record TextChunk(String text, long startSeq, long endSeq, boolean hardSplit) {
    }

    private record Turn(String text, long startSeq, long endSeq) {
    }

    private record Sentence(String text, long seq, boolean hard) {
    }

    private record RawChunk(String text, long startSeq, long endSeq, boolean hardSplit) {
    }
}
