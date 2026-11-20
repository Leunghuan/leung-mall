package com.leung.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.leung.entity.BusinessAudit;

/** 仅基础读写映射；不在Mapper中执行支付/退款或更改订单。 */
public interface BusinessAuditMapper extends BaseMapper<BusinessAudit> {
    default BusinessAudit findByEventId(String value) {
        return selectOne(Wrappers.<BusinessAudit>lambdaQuery().eq(BusinessAudit::getEventId, value));
    }
}
