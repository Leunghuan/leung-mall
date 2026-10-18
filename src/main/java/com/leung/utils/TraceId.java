package com.leung.utils;

import cn.hutool.core.util.IdUtil;
import org.slf4j.MDC;

/** traceId 的唯一出入口，读写都走 MDC，日志里用 %X{traceId} 取。 */
public final class TraceId {

    public static final String MDC_KEY = "traceId";
    public static final String HEADER = "X-Trace-Id";

    private TraceId() {
    }

    /** 16 位十六进制：日志每行都要带它，越短越好 */
    public static String newId() {
        return IdUtil.fastSimpleUUID().substring(0, 16);
    }

    /** MQ 生产端取它写进消息体，消费端再塞回 MDC（ThreadLocal 过不了线程边界） */
    public static String current() {
        return MDC.get(MDC_KEY);
    }

    public static void set(String traceId) {
        if (traceId != null && !traceId.isEmpty()) {
            MDC.put(MDC_KEY, traceId);
        }
    }

    public static void clear() {
        MDC.remove(MDC_KEY);
    }
}
