package com.marking.aimarkingsystem.agent.session;

/**
 * 会话中的一条消息（Redis 里按 JSON 存储）。
 *
 * seq 由 Redis INCR 生成，单调递增，用于两件事：
 * 1. 长期记忆归档的水位线（只处理上次归档之后的消息，避免重复 embedding）；
 * 2. 切片回溯（每个 chunk 记录它覆盖的 seq 范围）。
 */
public record ChatMessage(long seq, String role, String content) {

    public static final String ROLE_USER = "user";

    public static final String ROLE_ASSISTANT = "assistant";
}
