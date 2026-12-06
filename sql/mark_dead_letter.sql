-- ============================================================
-- 死信消息留存表：解决 DeadLetterConsumer "只打日志 + ack" 后消息彻底丢失、
-- 无法告警、无法批量重投的问题。
--
-- 设计要点：
-- 1. 一个任务只保留一条记录（uk_task_no）：同一任务多次进死信时累加 event_count，
--    更新 message_body / error_msg / retry_count 快照，避免刷屏；
-- 2. status 表达补偿状态：0 待自动处理、1 已重投待结果、2 已解决/已忽略、3 自动重投达上限需人工；
-- 3. 定时任务只扫这张表（不扫 RabbitMQ DLQ），按 status + update_time 做重投与告警；
-- 4. 重投最终仍走 MarkTaskRecoveryService，把 mark_task 状态重置为 0 后重新发 MQ。
--
-- 执行：mysql -uroot -p 库名 < sql/mark_dead_letter.sql
-- ============================================================

CREATE TABLE IF NOT EXISTS mark_task_dead_letter (
  id            BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
  task_id       BIGINT       NULL COMMENT 'mark_task 主键，任务被删时为空',
  task_no       VARCHAR(64)  NOT NULL COMMENT '任务编号（业务唯一键）',
  task_type     VARCHAR(20)  NULL COMMENT '任务类型：AI_MARK / OCR',
  answer_id     BIGINT       NULL COMMENT '关联答卷ID',
  retry_count   INT          NULL COMMENT '进入死信时 mark_task.retry_count 快照',
  error_msg     VARCHAR(1000) NULL COMMENT '最后一次失败原因',
  message_body  TEXT         NULL COMMENT '死信消息体原文（截断保护）',
  retry_times   INT          NOT NULL DEFAULT 0 COMMENT '死信补偿重投次数',
  status        TINYINT      NOT NULL DEFAULT 0 COMMENT '0待处理 1已重投待结果 2已解决/已忽略 3超过自动重投上限需人工',
  last_retry_time DATETIME   NULL COMMENT '最后一次补偿重投时间',
  alert_time    DATETIME     NULL COMMENT '最后一次告警时间',
  event_count   INT          NOT NULL DEFAULT 1 COMMENT '同一任务累计进入死信次数',
  create_time   DATETIME     NULL,
  update_time   DATETIME     NULL,
  UNIQUE KEY uk_task_no (task_no),
  KEY idx_status_update (status, update_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='异步任务死信留存与补偿记录';
