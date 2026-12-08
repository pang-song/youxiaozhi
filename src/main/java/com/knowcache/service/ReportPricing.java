package com.knowcache.service;

/**
 * F12 报表费用估算单价（常量）。
 *
 * <p>{@code application.yml} 不归 W2c 所有（W2a 独占），故单价以常量定义。
 * 口径随报表响应的 {@code definition} 一起返回，明确标注为<b>估算</b>、非账单实价。</p>
 */
public final class ReportPricing {

    /** 输入（prompt）token 单价：¥1 / 百万 token（估算）。 */
    public static final double INPUT_YUAN_PER_MILLION_TOKENS = 1.0;

    /** 输出（completion）token 单价：¥4 / 百万 token（估算）。 */
    public static final double OUTPUT_YUAN_PER_MILLION_TOKENS = 4.0;

    public static final String ESTIMATE_NOTE =
            "估算口径：窗口内 prompt_tokens×输入单价 + completion_tokens×输出单价；"
                    + "单价为代码常量估算值（input ¥1/M、output ¥4/M），非账单实价";

    private ReportPricing() {
    }

    /** 估算费用（元，保留 4 位小数）。 */
    public static double estimate(long promptTokens, long completionTokens) {
        double yuan = promptTokens / 1_000_000.0 * INPUT_YUAN_PER_MILLION_TOKENS
                + completionTokens / 1_000_000.0 * OUTPUT_YUAN_PER_MILLION_TOKENS;
        return Math.round(yuan * 10_000.0) / 10_000.0;
    }
}
