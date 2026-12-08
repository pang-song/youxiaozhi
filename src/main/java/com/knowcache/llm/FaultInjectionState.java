package com.knowcache.llm;

import org.springframework.stereotype.Component;

import java.util.Locale;

/**
 * F07 故障注入开关（契约 POST/GET /api/admin/fault-injection）。
 *
 * <p>内存态 {@code @Component}，重启即关；单故障模型——同一时刻至多一个故障开启，
 * 开启新故障会顶掉旧故障，便于演示脚本「开 → 提问 → 关」。</p>
 *
 * <p>消费方：{@code rag.AnswerService} 在每次问答前检查：
 * RETRIEVAL_EMPTY → 跳过检索走无证据兜底；LLM_TIMEOUT / LLM_ERROR → 不真调模型、
 * 直接走「超时/异常 → 重试 1 次 → 抽取式」降级路径；LLM_SLOW → 真调模型但先 sleep 3–5s。</p>
 */
@Component
public class FaultInjectionState {

    public enum Fault {
        /** 模拟模型超时：不真调模型，直接走超时降级（重试 1 次 → 抽取式）。 */
        LLM_TIMEOUT,
        /** 模拟模型异常：同上，错误文案不同。 */
        LLM_ERROR,
        /** 模拟检索两路全空：跳过检索 → 兜底话术 + needHuman=true。 */
        RETRIEVAL_EMPTY,
        /** 真调模型，但先 sleep 3–5 秒，演示慢响应。 */
        LLM_SLOW;

        /** 解析契约枚举值；非法返回 null（由调用方转 40000）。 */
        public static Fault parse(String value) {
            if (value == null) {
                return null;
            }
            String v = value.trim().toUpperCase(Locale.ROOT);
            for (Fault f : values()) {
                if (f.name().equals(v)) {
                    return f;
                }
            }
            return null;
        }
    }

    /** null = 全部关闭。 */
    private volatile Fault active;

    public synchronized void enable(Fault fault) {
        this.active = fault;
    }

    /** 只关指定故障；若当前开启的是别的故障则不动。 */
    public synchronized void disable(Fault fault) {
        if (this.active == fault) {
            this.active = null;
        }
    }

    public Fault active() {
        return active;
    }

    public boolean isActive(Fault fault) {
        return active == fault;
    }
}
