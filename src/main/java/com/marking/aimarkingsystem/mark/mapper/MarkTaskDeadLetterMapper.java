package com.marking.aimarkingsystem.mark.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.marking.aimarkingsystem.mark.entity.MarkTaskDeadLetter;
import org.apache.ibatis.annotations.Mapper;

/**
 * 死信留存表 Mapper：单表 CRUD + 状态查询，由 MyBatis-Plus 提供。
 */
@Mapper
public interface MarkTaskDeadLetterMapper extends BaseMapper<MarkTaskDeadLetter> {
}
