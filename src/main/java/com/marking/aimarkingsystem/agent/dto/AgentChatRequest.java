package com.marking.aimarkingsystem.agent.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;
import java.util.List;

/**
 * 教师助手对话入参。
 *
 * 会话模式（推荐）：先调用创建会话接口拿到 sessionId，后续只传 sessionId + 新消息，
 * 历史和长期记忆都由服务端从 Redis / 记忆表读取，前端不再回传整段对话。
 *
 * 兼容模式：不传 sessionId 时仍接受 history（旧前端），但不会持久化会话。
 */
@Data
@Schema(description = "教师助手对话请求")
public class AgentChatRequest implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    @Schema(description = "会话ID；为空时后端自动新建会话并随结果返回")
    private String sessionId;

    @NotNull(message = "答卷ID不能为空")
    @Schema(description = "当前查看的答卷ID", example = "101")
    private Long answerId;

    @NotBlank(message = "问题不能为空")
    @Schema(description = "教师问题", example = "第15题为什么只给了8分？")
    private String message;

    @Deprecated
    @Schema(description = "历史对话（兼容旧前端；传了 sessionId 后不需要）")
    private List<ChatTurn> history;

    @Data
    @Schema(description = "一轮历史对话")
    public static class ChatTurn implements Serializable {

        @Serial
        private static final long serialVersionUID = 1L;

        @Schema(description = "角色：user / assistant", example = "user")
        private String role;

        @Schema(description = "内容")
        private String content;
    }
}
