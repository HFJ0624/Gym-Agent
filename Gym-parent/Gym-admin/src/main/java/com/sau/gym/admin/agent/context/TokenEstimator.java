package com.sau.gym.admin.agent.context;

/**
 * 作者:hfj
 * 功能:上下文 Token 估算器
 * 说明:
 * 这里没有使用模型服务商的分词器，属于估算而非精确计数:
 * 1. ASCII 字符按 4 个字符约 1 Token 估算。
 * 2. 中文等非 ASCII 字符按 1 个字符约 1 Token 估算。
 * 该估算偏保守，用于预算裁剪足够安全，但不应作为计费依据。
 */
public final class TokenEstimator {

    private TokenEstimator() {
    }

    /**
     * 估算一段文本的 Token 数
     * @param text 待估算的文本
     * @return 估算得到的token数量
     */
    public static int estimate(String text) {

        //为空返回0
        if (text == null || text.isEmpty()) {
            return 0;
        }

        // ascii字符计数
        int ascii = 0;

        // 非ascii字符计数（中文、全角符号等）
        int nonAscii = 0;

        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) < 128) {
                ascii++;
            } else {
                nonAscii++;
            }
        }

        // 每4个ASCII字符折合1个token，向上取整；非ASCII一字一token，求和返回
        return (int) Math.ceil(ascii / 4.0D) + nonAscii;
    }

}
