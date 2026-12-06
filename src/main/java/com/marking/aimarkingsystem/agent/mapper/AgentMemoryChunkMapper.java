package com.marking.aimarkingsystem.agent.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.marking.aimarkingsystem.agent.entity.AgentMemoryChunk;
import org.apache.ibatis.annotations.Mapper;

/**
 * 长期记忆切片 Mapper：单表 CRUD 由 MyBatis-Plus 提供。
 * 相似度打分在应用层完成，不写自定义 SQL，便于后续整体迁移到 pgvector。
 */
@Mapper
public interface AgentMemoryChunkMapper extends BaseMapper<AgentMemoryChunk> {
}
