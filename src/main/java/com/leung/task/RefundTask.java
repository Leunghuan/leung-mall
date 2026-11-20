package com.leung.task;
import com.leung.config.RefundProperties;
import com.leung.entity.RefundRecord;
import com.leung.service.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import javax.annotation.PreDestroy;
import java.util.concurrent.*;

/** 领取提交后才调用渠道；完成失败可重试同一个refundNo，宕机则等租约到期重新领取。 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name={"leung.payment.mock-enabled","leung.refund.enabled"},havingValue="true")
public class RefundTask {
    private final RefundService refunds;
    private final MockRefundChannel channel;
    private final RefundProperties properties;
    private ScheduledExecutorService worker;
    @EventListener(ApplicationReadyEvent.class) public void start() {
        worker=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"mock-refund-worker");t.setDaemon(true);return t;});
        worker.scheduleWithFixedDelay(this::poll,0,properties.getPollMs(),TimeUnit.MILLISECONDS);
    }
    @PreDestroy public void stop() {
        if(worker!=null) {
            worker.shutdown();
            try { if(!worker.awaitTermination(10,TimeUnit.SECONDS)) worker.shutdownNow(); }
            catch(InterruptedException e) { worker.shutdownNow();Thread.currentThread().interrupt(); }
        }
    }
    private void poll() {
        try { runOnce(); } catch(Exception e) { log.error("退款轮次失败，持久流水等待恢复",e); }
    }
    public synchronized void runOnce() {
        if(!properties.isEnabled()) return;
        for(Long id:refunds.candidates()) {
            try {
                RefundRecord row=refunds.claim(id); if(row==null) continue;
                try {
                    if(!refunds.complete(row,channel.refund(row))) log.warn("退款旧租约不能提交，等待当前领取者恢复：refundNo={}",row.getRefundNo());
                } catch(Exception e) {
                    log.warn("退款执行/回写失败，保持同号恢复：refundNo={} error={}",row.getRefundNo(),e.getClass().getSimpleName());
                    refunds.retry(row,e);
                }
            } catch(Exception e) { log.error("退款任务失败，下一轮继续：id={}",id,e); }
        }
    }
}
