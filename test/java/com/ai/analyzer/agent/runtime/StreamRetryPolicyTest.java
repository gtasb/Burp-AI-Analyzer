package com.ai.analyzer.agent.runtime;

import io.agentscope.core.model.transport.HttpTransportException;
import io.agentscope.extensions.model.openai.exception.OpenAIException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.concurrent.CancellationException;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("StreamRetryPolicy - 流式错误可重试判定与退避")
class StreamRetryPolicyTest {

    @Test
    @DisplayName("timeout / SocketTimeoutException / IOException 可重试")
    void transientIoErrorsAreRetryable() {
        assertThat(StreamRetryPolicy.isRetryable(new SocketTimeoutException("timeout"))).isTrue();
        assertThat(StreamRetryPolicy.isRetryable(new IOException("connection reset"))).isTrue();
        assertThat(StreamRetryPolicy.isRetryable(new HttpTransportException("SSE stream read failed: timeout"))).isTrue();
        assertThat(StreamRetryPolicy.isRetryable(new RuntimeException("wrapped",
                new HttpTransportException("SSE stream read failed: timeout", new SocketTimeoutException("timeout"))))).isTrue();
    }

    @Test
    @DisplayName("无状态码 / 429 / 5xx 可重试，其他 4xx 不可重试")
    void httpStatusClassification() {
        assertThat(StreamRetryPolicy.isRetryableStatus(408)).isTrue();
        assertThat(StreamRetryPolicy.isRetryableStatus(429)).isTrue();
        assertThat(StreamRetryPolicy.isRetryableStatus(500)).isTrue();
        assertThat(StreamRetryPolicy.isRetryableStatus(502)).isTrue();
        assertThat(StreamRetryPolicy.isRetryableStatus(503)).isTrue();
        assertThat(StreamRetryPolicy.isRetryableStatus(504)).isTrue();
        assertThat(StreamRetryPolicy.isRetryableStatus(400)).isFalse();
        assertThat(StreamRetryPolicy.isRetryableStatus(401)).isFalse();
        assertThat(StreamRetryPolicy.isRetryableStatus(403)).isFalse();
        assertThat(StreamRetryPolicy.isRetryableStatus(404)).isFalse();

        assertThat(StreamRetryPolicy.isRetryable(new HttpTransportException("HTTP error 401", 401, "unauthorized"))).isFalse();
        assertThat(StreamRetryPolicy.isRetryable(new HttpTransportException("HTTP error 429", 429, "rate limited"))).isTrue();
        assertThat(StreamRetryPolicy.isRetryable(new HttpTransportException("HTTP error 503", 503, "busy"))).isTrue();
        // OpenAIException 实现 ModelHttpException：按状态码判定
        assertThat(StreamRetryPolicy.isRetryable(new OpenAIException("bad request", 400, "{\"error\":\"bad\"}"))).isFalse();
        assertThat(StreamRetryPolicy.isRetryable(new OpenAIException("overloaded", 529, "{}"))).isTrue();
        assertThat(StreamRetryPolicy.isRetryable(new OpenAIException("transport",
                new HttpTransportException("SSE stream read failed: timeout", new SocketTimeoutException("timeout"))))).isTrue();
    }

    @Test
    @DisplayName("编程错误/取消/中断不重试")
    void permanentErrorsAreNotRetryable() {
        assertThat(StreamRetryPolicy.isRetryable(new IllegalArgumentException("bad"))).isFalse();
        assertThat(StreamRetryPolicy.isRetryable(new IllegalStateException("bad state"))).isFalse();
        assertThat(StreamRetryPolicy.isRetryable(new NullPointerException("npe"))).isFalse();
        assertThat(StreamRetryPolicy.isRetryable(new CancellationException("cancelled"))).isFalse();
        assertThat(StreamRetryPolicy.isRetryable(new InterruptedException("interrupted"))).isFalse();
        assertThat(StreamRetryPolicy.isRetryable(null)).isFalse();
    }

    @Test
    @DisplayName("无结构化类型的瞬态文案兜底匹配")
    void messageFallback() {
        assertThat(StreamRetryPolicy.isRetryable(new RuntimeException("SSE stream read failed: timeout"))).isTrue();
        assertThat(StreamRetryPolicy.isRetryable(new RuntimeException("Connection reset by peer"))).isTrue();
        assertThat(StreamRetryPolicy.isRetryable(new RuntimeException("invalid api key"))).isFalse();
    }

    @Test
    @DisplayName("指数退避与上限")
    void backoffSequence() {
        assertThat(StreamRetryPolicy.backoffMs(1, 2000, 30000)).isEqualTo(2000);
        assertThat(StreamRetryPolicy.backoffMs(2, 2000, 30000)).isEqualTo(4000);
        assertThat(StreamRetryPolicy.backoffMs(3, 2000, 30000)).isEqualTo(8000);
        assertThat(StreamRetryPolicy.backoffMs(4, 2000, 30000)).isEqualTo(16000);
        assertThat(StreamRetryPolicy.backoffMs(5, 2000, 30000)).isEqualTo(30000);
        assertThat(StreamRetryPolicy.backoffMs(1, 0, 30000)).isZero();
        assertThat(StreamRetryPolicy.backoffMs(0, 2000, 30000)).isZero();
    }

    @Test
    @DisplayName("错误摘要单行且限长")
    void describeCompact() {
        String d = StreamRetryPolicy.describe(new OpenAIException(
                "HTTP transport error during streaming:\nSSE stream read failed: timeout",
                new SocketTimeoutException("timeout")));
        assertThat(d).doesNotContain("\n").contains("SSE stream read failed: timeout");
        assertThat(StreamRetryPolicy.describe(null)).isEqualTo("unknown error");
        assertThat(StreamRetryPolicy.describe(new RuntimeException("x".repeat(400))).length()).isLessThanOrEqualTo(160);
    }
}
