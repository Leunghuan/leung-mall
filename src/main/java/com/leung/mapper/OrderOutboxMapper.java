package com.leung.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.leung.entity.OrderOutbox;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import java.util.List;

/** 普通读写使用MyBatis-Plus；领取与结果回写使用带条件的SQL，所有时间判断来自数据库。 */
public interface OrderOutboxMapper extends BaseMapper<OrderOutbox> {
    // 类型参与候选查询和原子领取，两个处理器不会互相领取对方的任务。
    String ELIGIBLE = " event_type=#{eventType} AND ((status='PENDING' AND next_retry_at<=CURRENT_TIMESTAMP)"
            + " OR (status='PROCESSING' AND lease_until<=CURRENT_TIMESTAMP))";
    String OWNED = " id=#{id} AND status='PROCESSING' AND lease_owner=#{owner} AND lease_until>CURRENT_TIMESTAMP";

    @Select("SELECT id FROM tb_order_outbox WHERE " + ELIGIBLE + " ORDER BY id LIMIT #{size}")
    List<Long> candidates(@Param("eventType") String eventType, @Param("size") int size);

    /** 查询只是候选；这个原子UPDATE才决定谁真正领取到任务。 */
    @Update("UPDATE tb_order_outbox SET status='PROCESSING',attempts=attempts+1,lease_owner=#{owner},"
            + "lease_until=TIMESTAMPADD(SECOND,#{seconds},CURRENT_TIMESTAMP),update_time=CURRENT_TIMESTAMP"
            + " WHERE id=#{id} AND attempts<#{maxAttempts} AND " + ELIGIBLE)
    int claim(@Param("id") Long id, @Param("eventType") String eventType,
              @Param("owner") String owner, @Param("seconds") int seconds,
              @Param("maxAttempts") int maxAttempts);

    /** 最后一次领取后进程退出也会走到这里，避免达到上限的过期租约永远卡在PROCESSING。 */
    @Update("UPDATE tb_order_outbox SET status='FAILED',lease_owner=NULL,lease_until=NULL,"
            + "last_error=COALESCE(last_error,'达到最大尝试次数，需人工核查'),update_time=CURRENT_TIMESTAMP"
            + " WHERE id=#{id} AND attempts>=#{maxAttempts} AND " + ELIGIBLE)
    int failExhausted(@Param("id") Long id, @Param("eventType") String eventType, @Param("maxAttempts") int maxAttempts);

    @Update("UPDATE tb_order_outbox SET status='SUCCEEDED',completed_at=CURRENT_TIMESTAMP,"
            + "lease_owner=NULL,lease_until=NULL,last_error=NULL,update_time=CURRENT_TIMESTAMP WHERE " + OWNED)
    int succeed(@Param("id") Long id, @Param("owner") String owner);

    @Update("UPDATE tb_order_outbox SET status=CASE WHEN attempts>=#{maxAttempts} THEN 'FAILED' ELSE 'PENDING' END,"
            + "next_retry_at=TIMESTAMPADD(SECOND,#{delay},CURRENT_TIMESTAMP),lease_owner=NULL,lease_until=NULL,"
            + "last_error=#{error},update_time=CURRENT_TIMESTAMP WHERE " + OWNED)
    int retry(@Param("id") Long id, @Param("owner") String owner, @Param("delay") int delay,
              @Param("maxAttempts") int maxAttempts, @Param("error") String error);

    @Update("UPDATE tb_order_outbox SET status='FAILED',lease_owner=NULL,lease_until=NULL,"
            + "last_error=#{error},update_time=CURRENT_TIMESTAMP WHERE " + OWNED)
    int reject(@Param("id") Long id, @Param("owner") String owner, @Param("error") String error);
}
