package com.marking.aimarkingsystem.agent.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.marking.aimarkingsystem.agent.entity.AgentSessionSummary;
import org.apache.ibatis.annotations.Mapper;

/**
 * 会话摘要 Mapper：按 (username, answerId) 读写唯一摘要记录。
 */
@Mapper
public interface AgentSessionSummaryMapper extends BaseMapper<AgentSessionSummary> {
}
