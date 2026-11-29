package com.maxoperf.jmeter.llm;

/** Outcome of one stream. A {@code null} number means "not reported", never an estimate. */
final class LlmMetrics {
    final Long inputTokens;
    final Long outputTokens;
    final Double interTokenLatencyMs;
    final Double outputTokensPerSecond;
    /** Concatenated text deltas. */
    final String content;
    /** {@code null} on success, else {@code provider_error} or {@code stream_truncated}. */
    final String errorCode;

    LlmMetrics(Long inputTokens, Long outputTokens, Double interTokenLatencyMs,
               Double outputTokensPerSecond, String content, String errorCode) {
        this.inputTokens = inputTokens;
        this.outputTokens = outputTokens;
        this.interTokenLatencyMs = interTokenLatencyMs;
        this.outputTokensPerSecond = outputTokensPerSecond;
        this.content = content;
        this.errorCode = errorCode;
    }
}
