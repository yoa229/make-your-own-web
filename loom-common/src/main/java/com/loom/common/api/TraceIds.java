package com.loom.common.api;

import com.loom.common.util.IdGen;
import org.slf4j.MDC;

/**
 * 请求级 traceId：放在 MDC 里，既能进日志也能进响应信封。
 */
public final class TraceIds {

    public static final String MDC_KEY = "traceId";
    public static final String HEADER = "X-Trace-Id";

    private TraceIds() {
    }

    /** 取当前请求的 traceId；不在请求上下文时临时生成一个 */
    public static String current() {
        String existing = MDC.get(MDC_KEY);
        return existing != null ? existing : IdGen.randomHex(12);
    }
}
