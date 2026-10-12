package com.leung.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.leung.entity.MqConsumeLog;

/**
 * 启动类上已经有 @MapperScan("com.leung.mapper")，这里不用再加注解。
 */
public interface MqConsumeLogMapper extends BaseMapper<MqConsumeLog> {
}
