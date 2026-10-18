package com.leung.config;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;

import javax.annotation.Resource;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 秒杀结果计数：{@code leung_seckill_total{result="sold_out"}}。
 *
 * <p>秒杀的失败是 HTTP 200，"库存不足"和"重复下单"在 HTTP 指标里都是 0% 错误率。
 * 想知道今天失败在哪一类，只能按 result 打标签，否则只能 grep 日志。
 */
@Component
public class SeckillMetrics {

    public static final String METRIC = "leung_seckill_total";

    public static final String SUCCESS = "success";
    public static final String NOT_FOUND = "not_found";
    public static final String NOT_STARTED = "not_started";
    public static final String ENDED = "ended";
    public static final String SOLD_OUT = "sold_out";
    public static final String DUPLICATE = "duplicate";
    public static final String BUSY = "busy";

    private final Map<String, Counter> counters = new ConcurrentHashMap<>();

    @Resource
    private MeterRegistry meterRegistry;

    public void count(String result) {
        // 同名同标签的 Counter 注册是幂等的，所以缓存 + computeIfAbsent 足够
        counters.computeIfAbsent(result, r -> Counter.builder(METRIC)
                        .description("秒杀请求数，按结果分类")
                        .tag("result", r)
                        .register(meterRegistry))
                .increment();
    }
}
