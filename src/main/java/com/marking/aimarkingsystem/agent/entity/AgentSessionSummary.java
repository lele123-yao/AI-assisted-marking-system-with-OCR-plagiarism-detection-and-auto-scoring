package com.marking.aimarkingsystem.agent.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * Agent 会话全局摘要，对应表 agent_session_summary。
 *
 * 按 (username, answer_id) 唯一：同一教师对同一份答卷的所有会话共用一份长期摘要，
 * 每次归档新对话时把"旧摘要 + 新对话"重新压缩，硬性约束不会因为会话切换而丢失。
 */
@Data
@TableName("agent_session_summary")
public class AgentSessionSummary implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 最近一次生成摘要的会话ID，仅用于追溯来源 */
    private String sessionId;

    private String username;

    private Long answerId;

    /** 自然语言摘要，直接拼进 System Prompt */
    private String summary;

    /** 结构化约束 JSON：preferences / hardConstraints / coreNeeds / keyConditions / pending */
    private String constraintsJson;

    /** 累计参与摘要的消息条数，用于判断是否需要再次归档 */
    private Integer messageCount;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
