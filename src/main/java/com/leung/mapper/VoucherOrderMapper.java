package com.leung.mapper;

import com.leung.entity.VoucherOrder;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import java.time.LocalDateTime;
import java.util.List;

public interface VoucherOrderMapper extends BaseMapper<VoucherOrder> {

    /** 每轮扫描固定数据库截止时刻，避免扫描期间新到期的订单不断延长本轮。 */
    @Select("SELECT CURRENT_TIMESTAMP")
    LocalDateTime databaseNow();

    /** 按(expire_at,id)游标翻页；关单后status变化不会像OFFSET分页一样跳过下一页。 */
    @Select("<script>SELECT id,expire_at FROM tb_voucher_order"
            + " WHERE status=1 AND expire_at &lt;= #{cutoff}"
            + "<if test='cursorTime != null'> AND (expire_at &gt; #{cursorTime}"
            + " OR (expire_at=#{cursorTime} AND id &gt; #{cursorId}))</if>"
            + " ORDER BY expire_at,id LIMIT #{size}</script>")
    List<VoucherOrder> expiredPage(@Param("cutoff") LocalDateTime cutoff,
            @Param("cursorTime") LocalDateTime cursorTime, @Param("cursorId") Long cursorId,
            @Param("size") int size);

    /** 先取得订单行锁再决定返回结果；并发关单、未来支付都会在同一订单行上串行竞争。 */
    @Select("SELECT * FROM tb_voucher_order WHERE id=#{id} FOR UPDATE")
    VoucherOrder lockForClose(@Param("id") Long id);

    /** 最终闸门在数据库：未支付且已到固定截止时间；不使用JVM时间或消息中的期限。 */
    @Update("UPDATE tb_voucher_order SET status=4,cancel_time=CURRENT_TIMESTAMP,update_time=CURRENT_TIMESTAMP"
            + " WHERE id=#{id} AND status=1 AND expire_at<=CURRENT_TIMESTAMP")
    int closeExpired(@Param("id") Long id);
}
