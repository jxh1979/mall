package com.complex.platform.analytics;

// 文件版本：V0.01

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 第 888 条 888-R1（PGM:532「AI 结果只作为“待人工确认建议”」）：本机模型按提示词回的一段 JSON。available 为假时 content 为空，reason 是原因码：
 * disabled、non_loopback_base_url、timeout、connect_failed、http_状态码、invalid_response、interrupted。
 */
public record LocalLlmJson(boolean available, JsonNode content, String reason, String model) {

    static LocalLlmJson ok(JsonNode content, String model) {
        return new LocalLlmJson(true, content, null, model);
    }

    public static LocalLlmJson unavailable(String reason, String model) {
        return new LocalLlmJson(false, null, reason, model);
    }
}
