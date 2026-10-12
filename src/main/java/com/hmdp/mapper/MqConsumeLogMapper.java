package com.hmdp.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.hmdp.entity.MqConsumeLog;

/**
 * 启动类上已经有 @MapperScan("com.hmdp.mapper")，这里不用再加注解。
 */
public interface MqConsumeLogMapper extends BaseMapper<MqConsumeLog> {
}
