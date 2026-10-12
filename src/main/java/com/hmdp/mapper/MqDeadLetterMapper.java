package com.hmdp.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hmdp.entity.MqDeadLetter;

/**
 * 死信表 Mapper。@MapperScan("com.hmdp.mapper") 已经扫到，不需要额外注解。
 */
public interface MqDeadLetterMapper extends BaseMapper<MqDeadLetter> {
}
