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
 * Agent 长期记忆语义切片，对应表 agent_memory_chunk。
 *
 * 一条切片 = 若干完整句子合并后的文本，startSeq/endSeq 记录它覆盖的原始消息范围，
 * 便于回溯"这段记忆来自哪几轮对话"；hardSplit 标记超长单句被迫硬切的情况，用于监控切片质量。
 */
@Data
@TableName("agent_memory_chunk")
public class AgentMemoryChunk implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    @TableId(type = IdType.AUTO)
    private Long id;

    private String sessionId;

    /** 记忆归属用户（登录名） */
    private String username;

    /** 所属答卷ID，召回时与 username 一起做隔离 */
    private Long answerId;

    private Integer chunkIndex;

    private Long startSeq;

    private Long endSeq;

    private String chunkText;

    /** 1 表示超长单句硬切产生，0 表示按句边界正常切片 */
    private Integer hardSplit;

    /** JSON 数组；embedding 未配置时为空，召回降级为关键词打分 */
    private String embedding;

    private String model;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;
}
