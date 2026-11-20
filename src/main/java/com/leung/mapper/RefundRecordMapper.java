package com.leung.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.leung.entity.RefundRecord;
import org.apache.ibatis.annotations.*;
import java.util.List;

/** 仅基础读写映射；不在Mapper中执行支付/退款或更改订单。 */
public interface RefundRecordMapper extends BaseMapper<RefundRecord> {
    @Select("SELECT * FROM tb_refund_record WHERE id=#{id} FOR UPDATE")
    RefundRecord lock(@Param("id") Long id);

    default RefundRecord latestForOrder(Long orderId) {
        return selectOne(Wrappers.<RefundRecord>lambdaQuery().eq(RefundRecord::getOrderId, orderId).orderByDesc(RefundRecord::getId).last("LIMIT 1"));
    }

    @Select("SELECT id FROM tb_refund_record WHERE (status='PENDING' AND next_retry_at<=CURRENT_TIMESTAMP)"
            + " OR (status='PROCESSING' AND lease_until<=CURRENT_TIMESTAMP) ORDER BY next_retry_at,id LIMIT #{size}")
    List<Long> candidates(@Param("size") int size);

    /** 事务内先锁订单再锁流水，所有完成/恢复入口保持同一锁顺序。 */
    @Update("UPDATE tb_refund_record SET status='PROCESSING',attempts=attempts+1,lease_owner=#{owner},"
            + "lease_until=TIMESTAMPADD(SECOND,#{seconds},CURRENT_TIMESTAMP),update_time=CURRENT_TIMESTAMP"
            + " WHERE id=#{id} AND attempts<#{max} AND ((status='PENDING' AND next_retry_at<=CURRENT_TIMESTAMP)"
            + " OR (status='PROCESSING' AND lease_until<=CURRENT_TIMESTAMP))")
    int claim(@Param("id") Long id,@Param("owner") String owner,@Param("seconds") int seconds,@Param("max") int max);

    /** 显式清空租约；BaseMapper默认忽略NULL，不能用setLeaseOwner(null)误以为已经清空。 */
    @Update("UPDATE tb_refund_record SET status=#{status},lease_owner=NULL,lease_until=NULL,"
            + "next_retry_at=TIMESTAMPADD(SECOND,#{delay},CURRENT_TIMESTAMP),last_error=#{error},"
            + "failure_code=CASE WHEN #{status}='REVIEW' THEN 'RESULT_UNKNOWN' ELSE NULL END,update_time=CURRENT_TIMESTAMP"
            + " WHERE id=#{id}")
    int reschedule(@Param("id") Long id,@Param("status") String status,@Param("delay") int delay,@Param("error") String error);

    /** 异常回写也必须携带当前租约；不能让旧任务覆盖新领取者的状态。 */
    @Update("UPDATE tb_refund_record SET status=#{status},lease_owner=NULL,lease_until=NULL,"
            + "next_retry_at=TIMESTAMPADD(SECOND,#{delay},CURRENT_TIMESTAMP),last_error=#{error},"
            + "failure_code=CASE WHEN #{status}='REVIEW' THEN 'RESULT_UNKNOWN' ELSE NULL END,update_time=CURRENT_TIMESTAMP"
            + " WHERE id=#{id} AND status='PROCESSING' AND lease_owner=#{owner} AND lease_until>CURRENT_TIMESTAMP")
    int retryOwned(@Param("id") Long id,@Param("owner") String owner,@Param("status") String status,@Param("delay") int delay,@Param("error") String error);

    /** 成功回写再次由租约裁决；旧领取者或已经到期的凭证不能提交财务结果。 */
    @Update("UPDATE tb_refund_record SET status=#{status},channel_refund_no=#{channelNo},"
            + "refunded_at=CASE WHEN #{status}='SUCCEEDED' THEN CURRENT_TIMESTAMP ELSE NULL END,"
            + "completed_at=CURRENT_TIMESTAMP,failure_code=#{code},last_error=NULL,lease_owner=NULL,lease_until=NULL,update_time=CURRENT_TIMESTAMP"
            + " WHERE id=#{id} AND status='PROCESSING' AND lease_owner=#{owner} AND lease_until>CURRENT_TIMESTAMP")
    int complete(@Param("id") Long id,@Param("owner") String owner,@Param("status") String status,
                 @Param("channelNo") String channelNo,@Param("code") String code);

    @Update("UPDATE tb_refund_record SET status='PENDING',attempts=0,lease_owner=NULL,lease_until=NULL,"
            + "last_error=NULL,failure_code=NULL,next_retry_at=CURRENT_TIMESTAMP,update_time=CURRENT_TIMESTAMP WHERE id=#{id} AND status='REVIEW'")
    int resume(@Param("id") Long id);
    default RefundRecord findByRefundNo(String value) {
        return selectOne(Wrappers.<RefundRecord>lambdaQuery().eq(RefundRecord::getRefundNo, value));
    }
    /** 幂等键范围是用户+本类业务；相同键命中后仍须由后续服务核对订单、金额等内容。 */
    default RefundRecord findByRequestKey(Long userId, String requestKey) {
        return selectOne(Wrappers.<RefundRecord>lambdaQuery().eq(RefundRecord::getUserId, userId)
                .eq(RefundRecord::getRequestKey, requestKey));
    }
}
