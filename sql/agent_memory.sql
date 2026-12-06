-- ============================================================
-- Agent 双层记忆：长期记忆切片表 + 会话全局摘要表
--
-- 设计说明：
-- 1. agent_memory_chunk 存"语义切片"及其 embedding，召回范围按
--    (username, answer_id) 隔离，避免不同教师/不同试卷的历史互相污染；
-- 2. agent_session_summary 存该用户在该答卷下的全局摘要与结构化约束，
--    每次归档新对话时与旧摘要合并后覆盖更新（同一 user + answer 只有一条）；
-- 3. 向量仍然存 MySQL LONGTEXT，由应用层算余弦，与 agent_knowledge_vector 保持一致，
--    embedding 未配置时本列可为空，此时召回自动降级为关键词打分。
--
-- 执行：mysql -uroot -p ai_marking < sql/agent_memory.sql
-- ============================================================

CREATE TABLE IF NOT EXISTS agent_memory_chunk (
  id          BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
  session_id  VARCHAR(64)  NOT NULL COMMENT '会话ID',
  username    VARCHAR(64)  NOT NULL COMMENT '所属用户（登录名）',
  answer_id   BIGINT       NULL COMMENT '所属答卷ID，用于隔离不同试卷的长期记忆',
  chunk_index INT          NOT NULL DEFAULT 0 COMMENT '同一会话内切片序号',
  start_seq   BIGINT       NOT NULL DEFAULT 0 COMMENT '切片覆盖的起始消息序号',
  end_seq     BIGINT       NOT NULL DEFAULT 0 COMMENT '切片覆盖的结束消息序号',
  chunk_text  TEXT         NOT NULL COMMENT '切片正文（按句合并，含重叠句）',
  hard_split  TINYINT      NOT NULL DEFAULT 0 COMMENT '1 表示超长单句被迫硬切',
  embedding   LONGTEXT     NULL COMMENT 'JSON 数组；embedding 未配置时为空',
  model       VARCHAR(100) NULL COMMENT 'embedding 模型名',
  create_time DATETIME     NULL,
  KEY idx_session (session_id),
  KEY idx_user_answer (username, answer_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Agent 长期记忆语义切片';

CREATE TABLE IF NOT EXISTS agent_session_summary (
  id               BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
  session_id       VARCHAR(64)  NOT NULL COMMENT '最近一次生成摘要的会话ID',
  username         VARCHAR(64)  NOT NULL COMMENT '所属用户',
  answer_id        BIGINT       NULL COMMENT '所属答卷ID',
  summary          TEXT         NULL COMMENT '自然语言会话摘要',
  constraints_json TEXT         NULL COMMENT '结构化约束：偏好/硬约束/核心需求/关键条件/待办',
  message_count    INT          NOT NULL DEFAULT 0 COMMENT '累计参与摘要的消息条数',
  create_time      DATETIME     NULL,
  update_time      DATETIME     NULL,
  UNIQUE KEY uk_user_answer (username, answer_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='Agent 会话全局摘要（按用户+答卷聚合）';
