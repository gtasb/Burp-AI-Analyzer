package com.ai.analyzer.agent.runtime;

import io.agentscope.core.model.ModelHttpException;
import io.agentscope.core.model.transport.HttpTransportException;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;

/**
 * 流式模型调用失败后的自动重试策略。
 *
 * <p>AgentScope 的模型级重试（{@code ModelUtils.applyTimeoutAndRetry}）只在
 * “还没有可见内容输出”之前重试；一旦已经收到 thinking/text/tool_call 增量，
 * 中途的 SSE 读超时/连接断开会被直接放弃（“Skipping retry ... because visible content
 * was already emitted”）。对渗透分析这种长回合来说，等到 5 分钟读超时才失败再整轮停掉
 * 代价极大，所以由运行时在更高层补一次真正的兜底：
 * 回滚本次未完成的模型调用输出，复用 AgentScope 已持久化的会话状态自动重试。
 */
public final class StreamRetryPolicy {

    private StreamRetryPolicy() {
    }

    /** HTTP 状态码是否属于「重试可能成功」的瞬态错误。 */
    public static boolean isRetryableStatus(int code) {
        return code == 408 || code == 425 || code == 429 || (code >= 500 && code <= 599);
    }

    /**
     * 错误是否可自动重试。
     *
     * <p>沿 cause 链判定：传输层异常（无状态码的 HttpTransportException、IO/超时异常）
     * 与 408/425/429/5xx 可重试；明确的 4xx（鉴权失败/参数错误等）与编程类异常不重试。
     * 对没有结构化类型的包装异常退回到常见瞬态错误文案匹配。
     */
    public static boolean isRetryable(Throwable error) {
        if (error == null) return false;
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Throwable> queue = new ArrayDeque<>();
        queue.add(error);
        boolean transientHint = false;

        while (!queue.isEmpty()) {
            Throwable t = queue.poll();
            if (t == null || !seen.add(t) || seen.size() > 64) continue;

            if (t instanceof VirtualMachineError || t instanceof LinkageError
                    || t instanceof ThreadDeath || t instanceof AssertionError) {
                return false;
            }
            if (t instanceof InterruptedException || t instanceof CancellationException) {
                return false;
            }
            if (t instanceof IllegalArgumentException || t instanceof IllegalStateException
                    || t instanceof UnsupportedOperationException || t instanceof SecurityException
                    || t instanceof NullPointerException || t instanceof ClassCastException
                    || t instanceof IndexOutOfBoundsException) {
                return false;
            }
            if (t instanceof ModelHttpException http) {
                Integer code = http.getStatusCode();
                if (code != null) return isRetryableStatus(code);
            }
            if (t instanceof HttpTransportException transport) {
                Integer code = transport.getStatusCode();
                if (code == null) return true;
                return isRetryableStatus(code);
            }
            if (t instanceof SocketTimeoutException || t instanceof TimeoutException
                    || t instanceof IOException) {
                return true;
            }
            if (looksTransient(t.getMessage())) transientHint = true;
            Throwable cause = t.getCause();
            if (cause != null && cause != t) queue.add(cause);
        }
        return transientHint || looksTransient(fullMessage(error));
    }

    /** 指数退避：base、2*base、4*base……上限 maxMs（attempt 从 1 开始）。 */
    public static long backoffMs(int attempt, long baseMs, long maxMs) {
        if (attempt <= 0 || baseMs <= 0) return 0;
        long delay = baseMs;
        for (int i = 1; i < attempt; i++) {
            if (delay >= maxMs) return maxMs;
            delay = delay > Long.MAX_VALUE / 2 ? Long.MAX_VALUE : delay * 2;
        }
        return Math.min(delay, maxMs);
    }

    /** 错误摘要（单行、限长，供 UI 重试提示与日志使用）。 */
    public static String describe(Throwable error) {
        if (error == null) return "unknown error";
        Throwable root = error;
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        while (root.getCause() != null && root.getCause() != root && seen.add(root)) {
            root = root.getCause();
        }
        String msg = error.getMessage();
        if (msg == null || msg.isBlank()) msg = root.getMessage();
        if (msg == null || msg.isBlank()) msg = root.getClass().getSimpleName();
        String oneLine = msg.replaceAll("\\s+", " ").trim();
        if (oneLine.isEmpty()) oneLine = root.getClass().getSimpleName();
        return oneLine.length() > 160 ? oneLine.substring(0, 159) + "…" : oneLine;
    }

    private static boolean looksTransient(String message) {
        if (message == null || message.isBlank()) return false;
        String m = message.toLowerCase(java.util.Locale.ROOT);
        return m.contains("timeout") || m.contains("timed out")
                || m.contains("sse stream read failed")
                || m.contains("connection reset") || m.contains("connection closed")
                || m.contains("connection aborted") || m.contains("broken pipe")
                || m.contains("unexpected end of stream") || m.contains("premature close")
                || m.contains("stream was reset") || m.contains("reset by peer")
                || m.contains("temporarily unavailable") || m.contains("service unavailable")
                || m.contains("bad gateway") || m.contains("gateway timeout")
                || m.contains("overloaded") || m.contains("rate limit")
                || m.contains("too many requests") || m.contains("server error")
                || m.contains("try again");
    }

    private static String fullMessage(Throwable error) {
        StringBuilder sb = new StringBuilder();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable t = error; t != null && seen.add(t); t = t.getCause()) {
            if (t.getMessage() != null) sb.append(t.getMessage()).append(' ');
        }
        return sb.toString();
    }
}
