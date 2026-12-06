package com.marking.aimarkingsystem.agent.session;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.marking.aimarkingsystem.common.exception.BusinessException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 会话层（短期记忆）：用 Redis 保存最近的原始对话。
 *
 * Key 设计：
 * - chat:session:{sessionId}           会话元信息（用户、答卷、创建时间），JSON，TTL 24h；
 * - chat:session:{sessionId}:msgs      消息列表，RPUSH + LTRIM 只保留最近 N 条；
 * - chat:session:{sessionId}:seq       消息序号，INCR 保证单调递增，作为归档水位线；
 * - chat:session:{sessionId}:consolidated  已归档到的序号，避免重复 embedding；
 * - chat:memory:lock:{sessionId}       归档锁，SETNX 防止多实例重复归档。
 *
 * 为什么消息用 List 而不是整段 JSON：
 * 整段 JSON 需要"读-改-写"，并发两轮对话会互相覆盖；RPUSH/LTRIM 是原子操作，
 * 多实例集群下也不会丢消息，这也是"支持水平扩容"的关键。
 *
 * 容错：Redis 异常时 fail-open——不阻塞对话主链路，只是会话无法跨请求保留。
 */
@Service
public class AgentSessionService {

    private static final Logger log = LoggerFactory.getLogger(AgentSessionService.class);

    private static final String KEY_PREFIX = "chat:session:";
    private static final String MSG_SUFFIX = ":msgs";
    private static final String SEQ_SUFFIX = ":seq";
    private static final String CONSOLIDATED_SUFFIX = ":consolidated";
    private static final String LOCK_PREFIX = "chat:memory:lock:";

    /** 单条消息入库前的最大长度，避免一次粘贴超长文本把 Redis 撑爆 */
    private static final int MAX_MESSAGE_LENGTH = 4000;

    private static final Pattern SESSION_ID_PATTERN = Pattern.compile("[A-Za-z0-9_-]{8,64}");

    private final StringRedisTemplate redis;

    @Value("${agent.session.ttl-hours:24}")
    private long ttlHours;

    @Value("${agent.session.max-messages:40}")
    private int maxMessages;

    public AgentSessionService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** 会话元信息 */
    public record SessionInfo(String sessionId, String username, Long answerId, long createTime) {
    }

    // ==================== 创建与校验 ====================

    /** 创建会话：后端生成唯一 sessionId，前端只保存这个 id */
    public SessionInfo create(String username, Long answerId) {
        String sessionId = UUID.randomUUID().toString().replace("-", "");
        long now = System.currentTimeMillis();
        JSONObject meta = new JSONObject();
        meta.set("username", username);
        meta.set("answerId", answerId);
        meta.set("createTime", now);
        try {
            redis.opsForValue().set(metaKey(sessionId), meta.toString(), ttlHours, TimeUnit.HOURS);
        } catch (Exception e) {
            log.warn("创建会话写入 Redis 失败（已降级为临时会话）: {}", e.getMessage());
        }
        return new SessionInfo(sessionId, username, answerId, now);
    }

    /**
     * 读取并校验会话归属。
     *
     * - 会话不存在/已过期：明确提示前端新建会话；
     * - 归属或答卷不一致：拒绝访问，避免拿到别人的 sessionId 就能读历史；
     * - Redis 整体不可用：fail-open 放行（与项目"Redis 可选"的降级策略保持一致）。
     */
    public SessionInfo requireOwned(String sessionId, String username, Long answerId) {
        if (!StringUtils.hasText(sessionId) || !SESSION_ID_PATTERN.matcher(sessionId).matches()) {
            throw new BusinessException("会话ID格式不正确");
        }
        String raw;
        try {
            raw = redis.opsForValue().get(metaKey(sessionId));
        } catch (Exception e) {
            log.warn("读取会话失败（已降级放行）: sessionId={}, err={}", sessionId, e.getMessage());
            return new SessionInfo(sessionId, username, answerId, System.currentTimeMillis());
        }
        if (!StringUtils.hasText(raw)) {
            throw new BusinessException("会话不存在或已过期，请新建会话");
        }
        try {
            JSONObject meta = JSONUtil.parseObj(raw);
            String owner = meta.getStr("username");
            Long sessionAnswerId = meta.getLong("answerId");
            if (!username.equals(owner)) {
                throw new BusinessException("无权访问该会话");
            }
            if (answerId != null && sessionAnswerId != null && !answerId.equals(sessionAnswerId)) {
                throw new BusinessException("会话与当前答卷不一致，请新建会话");
            }
            return new SessionInfo(sessionId, owner, sessionAnswerId, meta.getLong("createTime", 0L));
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            log.warn("会话元信息解析失败: sessionId={}, err={}", sessionId, e.getMessage());
            throw new BusinessException("会话数据异常，请新建会话");
        }
    }

    // ==================== 消息读写 ====================

    /** 追加一条消息；序号由 Redis INCR 生成，RPUSH + LTRIM 原子裁剪 */
    public void append(String sessionId, String role, String content) {
        if (!StringUtils.hasText(sessionId) || !StringUtils.hasText(content)) {
            return;
        }
        String text = content.length() <= MAX_MESSAGE_LENGTH
                ? content
                : content.substring(0, MAX_MESSAGE_LENGTH);
        try {
            Long seq = redis.opsForValue().increment(seqKey(sessionId));
            if (seq == null) {
                return;
            }
            JSONObject message = new JSONObject();
            message.set("seq", seq);
            message.set("role", role);
            message.set("content", text);

            String msgKey = msgKey(sessionId);
            redis.opsForList().rightPush(msgKey, message.toString());
            redis.opsForList().trim(msgKey, -maxMessages, -1);

            // 每次写入都续期，24h 内持续活跃的会话不会被意外清理
            redis.expire(msgKey, ttlHours, TimeUnit.HOURS);
            redis.expire(metaKey(sessionId), ttlHours, TimeUnit.HOURS);
            redis.expire(seqKey(sessionId), ttlHours * 2, TimeUnit.HOURS);
        } catch (Exception e) {
            log.warn("追加会话消息失败（已降级忽略）: sessionId={}, err={}", sessionId, e.getMessage());
        }
    }

    /** 最近 N 轮（约 N*2 条）原始消息，直接进 prompt */
    public List<ChatMessage> recentMessages(String sessionId, int turns) {
        int limit = Math.max(2, turns * 2);
        return readMessages(sessionId, limit);
    }

    /** 取水位线之后、归档截止序号之前的消息（截止序号之前的才是"久远对话"） */
    public List<ChatMessage> messagesBetween(String sessionId, long afterSeq, long maxSeq) {
        List<ChatMessage> result = new ArrayList<>();
        for (ChatMessage message : readMessages(sessionId, maxMessages)) {
            if (message.seq() > afterSeq && message.seq() <= maxSeq) {
                result.add(message);
            }
        }
        return result;
    }

    private List<ChatMessage> readMessages(String sessionId, int lastCount) {
        List<ChatMessage> messages = new ArrayList<>();
        try {
            List<String> raw = redis.opsForList().range(msgKey(sessionId), -lastCount, -1);
            if (raw == null) {
                return messages;
            }
            for (String item : raw) {
                ChatMessage message = parseMessage(item);
                if (message != null) {
                    messages.add(message);
                }
            }
        } catch (Exception e) {
            log.warn("读取会话消息失败（已降级返回空）: sessionId={}, err={}", sessionId, e.getMessage());
        }
        return messages;
    }

    private ChatMessage parseMessage(String raw) {
        try {
            JSONObject json = JSONUtil.parseObj(raw);
            return new ChatMessage(
                    json.getLong("seq", 0L),
                    json.getStr("role", ChatMessage.ROLE_ASSISTANT),
                    json.getStr("content", ""));
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== 水位线与锁 ====================

    /** 当前最大消息序号；Redis 不可用返回 0 */
    public long maxSeq(String sessionId) {
        try {
            String raw = redis.opsForValue().get(seqKey(sessionId));
            return StringUtils.hasText(raw) ? Long.parseLong(raw) : 0L;
        } catch (Exception e) {
            return 0L;
        }
    }

    /** 已归档到的消息序号 */
    public long consolidatedSeq(String sessionId) {
        try {
            String raw = redis.opsForValue().get(consolidatedKey(sessionId));
            return StringUtils.hasText(raw) ? Long.parseLong(raw) : 0L;
        } catch (Exception e) {
            return 0L;
        }
    }

    public void markConsolidated(String sessionId, long seq) {
        try {
            redis.opsForValue().set(consolidatedKey(sessionId), String.valueOf(seq),
                    ttlHours * 2, TimeUnit.HOURS);
        } catch (Exception e) {
            log.warn("更新记忆水位线失败: sessionId={}, err={}", sessionId, e.getMessage());
        }
    }

    /** 归档锁：拿不到锁说明其他实例正在归档，直接跳过即可 */
    public boolean tryLock(String sessionId) {
        try {
            Boolean acquired = redis.opsForValue()
                    .setIfAbsent(LOCK_PREFIX + sessionId, "1", 10, TimeUnit.MINUTES);
            return Boolean.TRUE.equals(acquired);
        } catch (Exception e) {
            log.warn("获取记忆归档锁失败，跳过本次归档: sessionId={}, err={}", sessionId, e.getMessage());
            return false;
        }
    }

    public void unlock(String sessionId) {
        try {
            redis.delete(LOCK_PREFIX + sessionId);
        } catch (Exception e) {
            log.warn("释放记忆归档锁失败: sessionId={}, err={}", sessionId, e.getMessage());
        }
    }

    // ==================== 查询与删除 ====================

    /** 会话历史（供前端恢复界面） */
    public List<ChatMessage> history(String sessionId) {
        return readMessages(sessionId, maxMessages);
    }

    public void delete(String sessionId) {
        try {
            redis.delete(List.of(metaKey(sessionId), msgKey(sessionId),
                    seqKey(sessionId), consolidatedKey(sessionId)));
        } catch (Exception e) {
            log.warn("删除会话失败: sessionId={}, err={}", sessionId, e.getMessage());
        }
    }

    private String metaKey(String sessionId) {
        return KEY_PREFIX + sessionId;
    }

    private String msgKey(String sessionId) {
        return KEY_PREFIX + sessionId + MSG_SUFFIX;
    }

    private String seqKey(String sessionId) {
        return KEY_PREFIX + sessionId + SEQ_SUFFIX;
    }

    private String consolidatedKey(String sessionId) {
        return KEY_PREFIX + sessionId + CONSOLIDATED_SUFFIX;
    }
}
