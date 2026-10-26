package com.leung.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.leung.entity.OrderReservation;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 普通读写交给 MyBatis-Plus；幂等补建与当前锁定读使用明确的 SQL。 */
public interface OrderReservationMapper extends BaseMapper<OrderReservation> {
    // 不覆盖首次时间和终态；消费者、转投、对账都可能首次发现同一笔预占。
    @Insert("INSERT INTO tb_order_reservation "
            + "(order_id,user_id,voucher_id,reserved_at,state,next_repair_at,release_status,release_retry_at,release_attempts) "
            + "VALUES (#{id},#{userId},#{voucherId},#{reservedAt},'PENDING',#{nextRepairAt},'NONE',0,0) "
            + "ON DUPLICATE KEY UPDATE order_id = order_id")
    int ensure(@Param("id") Long id, @Param("userId") Long userId, @Param("voucherId") Long voucherId,
               @Param("reservedAt") long reservedAt, @Param("nextRepairAt") long nextRepairAt);

    @Select("SELECT * FROM tb_order_reservation WHERE order_id = #{id} FOR UPDATE")
    OrderReservation lock(@Param("id") Long id);
}
