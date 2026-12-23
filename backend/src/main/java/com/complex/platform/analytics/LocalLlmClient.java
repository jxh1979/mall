package com.complex.platform.analytics;

import java.math.BigDecimal;

public interface LocalLlmClient {

    LocalLlmSuggestion suggestQuality(String sourceType, String sourceId, String redactedText);

    /** 第 888 条 888-R1（PGM:532 本地 AI 先做预处理）：开关打开且地址是本机。 */
    default boolean available() {
        return false;
    }

    /** 通用的结构化建议：按提示词让本机模型只回 JSON；送进来的文字须已脱敏，结果只作待人工确认的建议。 */
    default LocalLlmJson suggestJson(String systemPrompt, String redactedText) {
        return LocalLlmJson.unavailable("disabled", null);
    }
}

record LocalLlmSuggestion(
        String modelProvider,
        String modelVersion,
        String modelStatus,
        int qualityScore,
        String riskLevel,
        BigDecimal confidenceScore,
        String summary,
        int findingCount
) {
    static LocalLlmSuggestion completed(
            String modelProvider,
            String modelVersion,
            int qualityScore,
            String riskLevel,
            BigDecimal confidenceScore,
            String summary,
            int findingCount
    ) {
        return new LocalLlmSuggestion(
                modelProvider,
                modelVersion,
                "completed",
                qualityScore,
                riskLevel,
                confidenceScore,
                summary,
                findingCount
        );
    }

    static LocalLlmSuggestion unavailable(String reason, String modelVersion) {
        return new LocalLlmSuggestion(
                "local_llm",
                modelVersion,
                "unavailable",
                0,
                "suspicious",
                BigDecimal.ZERO,
                "local LLM unavailable: " + reason + "; manual review required",
                1
        );
    }

    static LocalLlmSuggestion failed(String reason, String modelVersion) {
        return new LocalLlmSuggestion(
                "local_llm",
                modelVersion,
                "failed",
                0,
                "suspicious",
                BigDecimal.ZERO,
                "local LLM failed: " + reason + "; manual review required",
                1
        );
    }
}
