package com.leung.mapper;

import com.leung.entity.VoucherOrder;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import java.time.LocalDateTime;
import java.util.List;
import com.leung.constant.OrderStatus;

public interface VoucherOrderMapper extends BaseMapper<VoucherOrder> {

    /** 每轮扫描固定数据库截止时刻，避免扫描期间新到期的订单不断延长本轮。 */
    @Select("SELECT CURRENT_TIMESTAMP")
    LocalDateTime databaseNow();

    /** 按(expire_at,id)游标翻页；关单后status变化不会像OFFSET分页一样跳过下一页。 */
    @Select("<script>SELECT id,expire_at FROM tb_voucher_order"
            + " WHERE status=" + OrderStatus.Codes.UNPAID + " AND expire_at &lt;= #{cutoff}"
            + "<if test='cursorTime != null'> AND (expire_at &gt; #{cursorTime}"
            + " OR (expire_at=#{cursorTime} AND id &gt; #{cursorId}))</if>"
            + " ORDER BY expire_at,id LIMIT #{size}</script>")
    List<VoucherOrder> expiredPage(@Param("cutoff") LocalDateTime cutoff,
            @Param("cursorTime") LocalDateTime cursorTime, @Param("cursorId") Long cursorId,
            @Param("size") int size);

    /** 支付和关单共用同一订单行锁；拿到锁后再读取状态，锁一直持有到事务结束。 */
    @Select("SELECT * FROM tb_voucher_order WHERE id=#{id} FOR UPDATE")
    VoucherOrder lockForUpdate(@Param("id") Long id);

    /**
     * 支付的最终闸门：与关单的expire_at<=当前时间互补，恰好到期时只能取消。
     * 必须在取得行锁后单独执行本语句，使CURRENT_TIMESTAMP按此条语句开始时间判断。
     * 核销窗口可以尚未开始，但不能已结束；金额/店铺再次核对订单快照，禁止客户端改价。
     */
    @Update("UPDATE tb_voucher_order SET status=" + OrderStatus.Codes.PAID
            + ",pay_type=0,pay_time=CURRENT_TIMESTAMP,update_time=CURRENT_TIMESTAMP"
            + " WHERE id=#{id} AND status=" + OrderStatus.Codes.UNPAID
            + " AND expire_at>CURRENT_TIMESTAMP AND use_end_time>CURRENT_TIMESTAMP"
            + " AND snapshot_version=1 AND pay_amount=#{amount} AND shop_id=#{shopId}")
    int payUnexpired(@Param("id") Long id, @Param("amount") Long amount, @Param("shopId") Long shopId);

    /** 核销窗口左闭右开；退款申请也只允许从2迁移，二者竞争同一行。 */
    @Update("UPDATE tb_voucher_order SET status=" + OrderStatus.Codes.REDEEMED + ",use_time=CURRENT_TIMESTAMP,update_time=CURRENT_TIMESTAMP"
            + " WHERE id=#{id} AND status=" + OrderStatus.Codes.PAID + " AND snapshot_version=1"
            + " AND use_begin_time<=CURRENT_TIMESTAMP AND use_end_time>CURRENT_TIMESTAMP")
    int redeemPaid(@Param("id") Long id);

    /** 只更新状态，不在申请时返库存；是否过核销期不影响未核销订单全额退款资格。 */
    @Update("UPDATE tb_voucher_order SET status=" + OrderStatus.Codes.REFUNDING + ",update_time=CURRENT_TIMESTAMP WHERE id=#{id} AND status=" + OrderStatus.Codes.PAID)
    int startRefund(@Param("id") Long id);

    @Update("UPDATE tb_voucher_order SET status=" + OrderStatus.Codes.REFUNDED + ",refund_time=CURRENT_TIMESTAMP,update_time=CURRENT_TIMESTAMP WHERE id=#{id} AND status=" + OrderStatus.Codes.REFUNDING)
    int finishRefund(@Param("id") Long id);

    /** 仅渠道明确拒绝退款时恢复已支付；超时/未知结果绝不能走这里。 */
    @Update("UPDATE tb_voucher_order SET status=" + OrderStatus.Codes.PAID + ",update_time=CURRENT_TIMESTAMP WHERE id=#{id} AND status=" + OrderStatus.Codes.REFUNDING)
    int rejectRefund(@Param("id") Long id);

    /** 最终闸门在数据库：未支付且已到固定截止时间；不使用JVM时间或消息中的期限。 */
    @Update("UPDATE tb_voucher_order SET status=" + OrderStatus.Codes.CANCELED + ",cancel_time=CURRENT_TIMESTAMP,update_time=CURRENT_TIMESTAMP"
            + " WHERE id=#{id} AND status=" + OrderStatus.Codes.UNPAID + " AND expire_at<=CURRENT_TIMESTAMP")
    int closeExpired(@Param("id") Long id);
}
