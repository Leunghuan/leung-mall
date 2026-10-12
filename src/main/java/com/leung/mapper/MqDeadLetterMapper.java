package com.leung.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.leung.entity.MqDeadLetter;

/**
 * 死信表 Mapper。@MapperScan("com.leung.mapper") 已经扫到，不需要额外注解。
 */
public interface MqDeadLetterMapper extends BaseMapper<MqDeadLetter> {
}
