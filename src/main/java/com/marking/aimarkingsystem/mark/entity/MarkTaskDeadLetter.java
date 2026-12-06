package com.marking.aimarkingsystem.mark.entity;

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
 * 死信消息留存记录，对应表 mark_task_dead_letter。
 *
 * 一条记录代表"某任务进过死信"，而不是"某条消息"：
 * 同一任务多次失败重试只累加 eventCount，保留最新消息体与失败原因，避免表膨胀。
 *
 * 状态机：
 * 0 待处理 → 1 已重投待结果 → 2 已解决/已忽略
 *          ↘ 3 自动重投达上限，转人工
 */
@Data
@TableName("mark_task_dead_letter")
public class MarkTaskDeadLetter implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    @TableId(type = IdType.AUTO)
    private Long id;

    /** mark_task 主键；任务被物理删除时为空，靠 taskNo 关联 */
    private Long taskId;

    private String taskNo;

    private String taskType;

    private Long answerId;

    /** 进入死信时 mark_task.retry_count 的快照 */
    private Integer retryCount;

    private String errorMsg;

    /** 死信消息体原文，截断后保存，便于事后排查 */
    private String messageBody;

    /** 死信补偿重投次数（与 mark_task.retry_count 相互独立） */
    private Integer retryTimes;

    /** 0 待处理，1 已重投待结果，2 已解决/已忽略，3 超过自动重投上限需人工 */
    private Integer status;

    private LocalDateTime lastRetryTime;

    private LocalDateTime alertTime;

    /** 同一任务累计进入死信次数 */
    private Integer eventCount;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createTime;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updateTime;
}
