package com.leung.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.leung.entity.Voucher;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import com.leung.dto.OrderSnapshotDTO;

import java.util.List;

public interface VoucherMapper extends BaseMapper<Voucher> {

    /** 同一次数据库读取冻结券与店铺内容；失效券/缺店铺不允许新建订单。 */
    @Select("SELECT v.pay_value AS pay_amount,v.actual_value AS voucher_value,v.shop_id,"
            + "s.name AS shop_name,v.title AS voucher_title,v.use_begin_time,v.use_end_time"
            + " FROM tb_voucher v JOIN tb_shop s ON s.id=v.shop_id WHERE v.id=#{id} AND v.status=1")
    OrderSnapshotDTO snapshotForOrder(@Param("id") Long id);

    List<Voucher> queryVoucherOfShop(@Param("shopId") Long shopId);
}
