package com.leung.order;
import com.leung.config.StockReleaseProperties;
import com.leung.dto.RefundRequest;
import com.leung.entity.OrderOutbox;
import com.leung.service.*;
import com.leung.task.RedisStockReleaseTask;
import com.leung.utils.RedisConstants;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.redisson.spring.data.connection.RedissonConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;

/** 真MySQL+临时Redis串起退款、持久归还和确认空窗；活动结束不重新开放售卖库存。 */
@EnabledIfEnvironmentVariable(named="STAGE4_TRADE_MYSQL",matches="true")
class RefundRedisIntegrationTest {
    @Test void refundReleaseRecoversConfirmationGapAndEndedSaleDoesNotReopen() throws Exception {
        Config cfg=new Config();cfg.setThreads(2).setNettyThreads(2);
        cfg.useSingleServer().setAddress("redis://127.0.0.1:"+System.getenv("STAGE2_REDIS_PORT")).setConnectionMinimumIdleSize(1).setConnectionPoolSize(2);
        RedissonClient client=Redisson.create(cfg);
        StringRedisTemplate redis=new StringRedisTemplate(new RedissonConnectionFactory(client));redis.afterPropertiesSet();
        try(TradeDatabase db=new TradeDatabase(true)) {
            OrderOutboxService real=db.context.getBean(OrderOutboxService.class);
            OrderOutboxService tasks=mock(OrderOutboxService.class,org.mockito.AdditionalAnswers.delegatesTo(real));
            RedisStockReleaseExecutor executor=new RedisStockReleaseExecutor(db.orders,db.stocks,redis);
            RedisStockReleaseTask task=new RedisStockReleaseTask(tasks,executor,new StockReleaseProperties());
            try {
                for(int index=0;index<2;index++) {
                    long id=TradeDatabase.BASE+40+index;db.paid(id);
                    String stock=RedisConstants.seckillStockKey(id),ledger=RedisConstants.seckillOrderKey(id),marker=RedisConstants.stockReleaseMarkerKey(id);
                    redis.opsForValue().set(stock,"9");redis.opsForHash().put(ledger,String.valueOf(id),String.valueOf(id));
                    RefundRequest request=new RefundRequest();request.setRequestKey("refund-redis-"+id);
                    db.refund.request(id,id,request);db.task.runOnce();assertEquals(10,db.stock(id));
                    OrderOutbox event=db.outbox.selectOne(Wrappers.<OrderOutbox>lambdaQuery().eq(OrderOutbox::getOrderId,id));
                    if(index==0) {
                        doThrow(new IllegalStateException("模拟Redis成功后DB确认失败")).when(tasks).succeed(any());
                        task.releaseOnce();assertEquals("10",redis.opsForValue().get(stock));
                        assertEquals("PROCESSING",db.outbox.selectById(event.getId()).getStatus());
                        db.jdbc.update("UPDATE tb_order_outbox SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP) WHERE id=?",event.getId());
                        reset(tasks);task.releaseOnce();assertEquals("10",redis.opsForValue().get(stock));
                    } else {
                        db.jdbc.update("UPDATE tb_seckill_voucher SET end_time=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP) WHERE voucher_id=?",id);
                        task.releaseOnce();assertEquals("9",redis.opsForValue().get(stock));assertTrue(redis.opsForValue().get(marker).endsWith(":ENDED"));
                    }
                    assertEquals("SUCCEEDED",db.outbox.selectById(event.getId()).getStatus());
                    assertEquals(Long.valueOf(-1),redis.getExpire(marker));assertEquals(String.valueOf(id),redis.opsForHash().get(ledger,String.valueOf(id)));
                    assertEquals(0,executor.release(event));
                    assertEquals(com.leung.dto.OrderCloseResult.NOT_UNPAID,db.context.getBean(OrderCloseService.class).closeExpiredOrder(id));
                    redis.delete(java.util.Arrays.asList(stock,ledger,marker));
                }
                System.out.println("[REFUND_REDIS_PASS] confirmedGapRecovered=true stockReturnedOnce=true endedSaleNotReopened=true ledgerPreserved=true");
            } finally{task.stop();}
        } finally{client.shutdown();}
    }
}
