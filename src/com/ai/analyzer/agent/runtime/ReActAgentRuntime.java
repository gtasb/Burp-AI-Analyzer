package com.ai.analyzer.agent.runtime;

import io.agentscope.core.ReActAgent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.Model;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.tool.Toolkit;
import org.reactivestreams.Subscription;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 每请求轻量 {@link ReActAgent} 运行时：被动扫描专用。
 *
 * <p>与 {@link AgentScopeAgentRuntime}（单例 {@code HarnessAgent} + workspace/memory/compaction）
 * 不同，本实现<b>每次 {@link #chat} 都新建一个裸 {@link ReActAgent}</b>（reason→tool→reply 循环），
 * 用后即关（{@link AutoCloseable}）。因此：
 * <ul>
 *   <li>无共享可变状态，天然隔离 —— 一个请求的工具调用/取消不会污染另一个请求；</li>
 *   <li>可被 {@code Semaphore} 安全地限定并发，实现「有界的模型并发预算」；</li>
 *   <li>无 workspace / session 持久化，跨请求的长期记忆交给共享资产图谱（笔记节点）承载。</li>
 * </ul>
 *
 * <p>只在 {@code Model} 与 {@code Toolkit} 两处共享（两者被设计为可跨 agent 复用），
 * 其余全部请求内局部。
 */
public class ReActAgentRuntime implements AgentRuntime {

    private final String agentName;
    private final Model model;
    private final String systemPrompt;
    private final Toolkit toolkit;
    /**
     * 单次 agent 运行的整体墙钟预算；{@code <= 0} 表示不限时（仍可由取消信号打断）。
     * 与 {@link AgentScopeAgentRuntime} 同理：原默认 10 分钟且无人覆盖，
     * 被动扫描里跑脚本/读大文件同样会整条断流。
     */
    private Duration timeout() {
        return chatTimeoutMs > 0 ? Duration.ofMillis(chatTimeoutMs) : null;
    }

    private final long chatTimeoutMs;
    private final int maxIters;
    private final int streamMaxRetries;
    private final long streamRetryBaseBackoffMs;
    private final long streamRetryMaxBackoffMs;
    private final List<io.agentscope.core.skill.repository.AgentSkillRepository> skillRepositories;
    /**
     * 在途的 chat（被动侧多请求并发）。cancelAll/shutdown 对每个发取消信号。
     *
     * <p>致命缺陷回归（实测）：旧实现只 cancel 上游订阅，Reactor 不会向下游发终止信号，
     * {@code blockLast()} 永久挂死——agent 线程卡住、调用方的信号量许可永不归还。
     * 现在每个 chat 的事件流都接 {@code takeUntilOther(cancelSignal)}，取消时下游立即 complete。
     */
    private final java.util.Set<ChatRun> activeRuns = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** shutdown 后为 true：chat 立即抛异常返回 */
    private volatile boolean closed;

    private static final class ChatRun {
        final CompletableFuture<String> future = new CompletableFuture<>();
        final reactor.core.publisher.Sinks.One<Boolean> cancelSignal = reactor.core.publisher.Sinks.one();
        volatile boolean cancelled;

        void cancel() {
            cancelled = true;
            cancelSignal.tryEmitValue(Boolean.TRUE);
        }
    }

    private ReActAgentRuntime(Builder builder) {
        this.agentName = builder.agentName;
        this.model = builder.model;
        this.systemPrompt = builder.systemPrompt;
        this.toolkit = builder.toolkit;
        this.chatTimeoutMs = builder.chatTimeoutMs;
        this.maxIters = builder.maxIters;
        this.streamMaxRetries = builder.streamMaxRetries;
        this.streamRetryBaseBackoffMs = builder.streamRetryBaseBackoffMs;
        this.streamRetryMaxBackoffMs = builder.streamRetryMaxBackoffMs;
        this.skillRepositories = builder.skillRepositories;
    }

    /** 构建一个 ReActAgent；被动扫描每请求一个，用后即关。 */
    private ReActAgent buildAgent() {
        var builder = ReActAgent.builder()
                .name(agentName)
                .model(model)
                .toolkit(toolkit)
                .maxIters(maxIters)
                .permissionContext(PermissionContextState.builder()
                        .mode(PermissionMode.BYPASS)
                        .build())
                // 2.0.3：会话状态并发写入冲突策略（每请求 agent 并发场景下允许覆盖而不是抛错）
                .conflictPolicy(io.agentscope.core.state.ConflictPolicy.OVERWRITE)
                .toolExecutionConfig(ExecutionConfig.builder()
                        .timeout(Duration.ofSeconds(120))
                        // 1 次：超时重试会把有副作用的工具（发包/写文件/执行命令）再跑一遍（实测双跑）
                        .maxAttempts(1)
                        .build())
                // 工具调用调度守卫：执行前修复近义调用（与 Harness 侧同一套规则）
                .middleware(new ToolCallGuardMiddleware(msg ->
                        com.ai.analyzer.util.AppLogBuffer.info("ToolCallGuard", msg)));
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            builder.sysPrompt(systemPrompt);
        }
        if (skillRepositories != null && !skillRepositories.isEmpty()) {
            builder.skillRepositories(skillRepositories);
        }
        return builder.build();
    }

    /**
     * 预热：提前构建并关闭一个 agent，把类加载与技能仓库扫描等一次性成本
     * 从「第一次被动扫描」挪到插件加载后的后台线程。
     */
    public void warmup() {
        if (closed) return;
        try (ReActAgent ignored = buildAgent()) {
            // 只为触发初始化
        } catch (Exception e) {
            com.ai.analyzer.util.DebugContext.log("ReActAgentRuntime", "warmup_failed",
                    java.util.Map.of("error", String.valueOf(e.getMessage())));
        }
    }

    @Override
    public StreamSession chat(String userMessage, String sessionId, RuntimeEventListener listener) {
        return chat(List.of(ChatMessage.user(userMessage)), sessionId, listener);
    }

    @Override
    public StreamSession chat(List<ChatMessage> messages, String sessionId, RuntimeEventListener listener) {
        if (closed) {
            throw new IllegalStateException("ReActAgentRuntime 已关闭");
        }
        ChatRun run = new ChatRun();
        CompletableFuture<String> future = run.future;
        String userId = System.getProperty("user.name", "burp-user");
        List<Msg> asMessages = AgentScopeAgentRuntime.toAgentScopeMessages(messages);
        RuntimeContext ctx = RuntimeContext.builder()
                .sessionId(sessionId)
                .userId(userId)
                .build();

        StreamSession session = new ReactiveStreamSession(future, run::cancel, timeout());
        activeRuns.add(run);
        if (closed) {
            // 与 shutdown 竞态：shutdown 可能已遍历完 activeRuns
            run.cancel();
        }

        try {
            // 每请求一个 agent，用后即关（AutoCloseable）
            try (ReActAgent agent = buildAgent()) {
                List<Msg> currentMessages = asMessages;
                int consecutiveFailures = 0;
                while (!run.cancelled) {
                    final boolean[] attemptHadOutput = {false};
                    final boolean[] progress = {false};
                    reactor.core.publisher.Flux<AgentEvent> stream =
                            agent.streamEvents(currentMessages, ctx)
                                    .doOnNext(event -> {
                                        if (!run.cancelled) {
                                            trackAttempt(event, attemptHadOutput, progress);
                                            translate(event, listener);
                                        }
                                    })
                                    // 取消信号：取消上游并让下游 complete，blockLast 立即返回
                                    .takeUntilOther(run.cancelSignal.asMono())
                                    .doOnComplete(() -> {
                                        if (!run.cancelled) listener.onComplete();
                                    });
                    Throwable streamError = null;
                    try {
                        // blockLast(Duration) 内部直接调 timeout.toNanos()，传 null 会 NPE；
                        // 不限时（chatTimeoutMs <= 0，默认）必须用无参重载（仍可经订阅取消打断）。
                        if (timeout() != null) {
                            stream.blockLast(timeout());
                        } else {
                            stream.blockLast();
                        }
                    } catch (Exception e) {
                        streamError = e;
                    }
                    if (run.cancelled) {
                        break;
                    }
                    if (streamError != null) {
                        if (progress[0]) {
                            consecutiveFailures = 0;
                        }
                        // 与 active 运行时一致：已输出过可见内容后的中途断流
                        // （SSE 读超时/连接重置）由运行时兜底回滚并复用会话状态重试。
                        boolean canRetry = streamMaxRetries > 0
                                && consecutiveFailures < streamMaxRetries
                                && attemptHadOutput[0]
                                && StreamRetryPolicy.isRetryable(streamError);
                        if (canRetry) {
                            consecutiveFailures++;
                            long backoff = StreamRetryPolicy.backoffMs(consecutiveFailures,
                                    streamRetryBaseBackoffMs, streamRetryMaxBackoffMs);
                            String reason = StreamRetryPolicy.describe(streamError);
                            String notice = "第 " + consecutiveFailures + "/" + streamMaxRetries
                                    + " 次自动重试：" + reason;
                            com.ai.analyzer.util.AppLogBuffer.info("ReActAgentRuntime",
                                    "流式请求中断，将回滚本次未完成输出并自动重试（等待 " + backoff + "ms）: " + notice);
                            listener.onEvent(RuntimeEvent.retrying(notice));
                            sleepCancellable(run, backoff);
                            if (run.cancelled) {
                                break;
                            }
                            currentMessages = List.of();
                            continue;
                        }
                        listener.onEvent(RuntimeEvent.error(streamError));
                        listener.onError(streamError);
                        future.completeExceptionally(streamError);
                        break;
                    }
                    break;
                }
            }
            if (run.cancelled) {
                // 取消（cancelAll/shutdown/session.cancel）：按契约回调 onError(CancellationException)
                java.util.concurrent.CancellationException ce =
                        new java.util.concurrent.CancellationException("分析已取消");
                if (!future.isDone()) {
                    listener.onError(ce);
                }
                future.cancel(true);
            } else {
                future.complete(null);
            }
        } catch (Exception e) {
            if (run.cancelled) {
                if (!future.isDone()) {
                    listener.onError(new java.util.concurrent.CancellationException("分析已取消"));
                }
                future.cancel(true);
            } else {
                // doOnError 已经把同一个异常上报并 completeExceptionally，这里不要重复上报
                if (!future.isDone()) {
                    listener.onEvent(RuntimeEvent.error(e));
                    listener.onError(e);
                }
                future.completeExceptionally(e);
            }
        } finally {
            activeRuns.remove(run);
        }

        return session;
    }

    /** 关闭：取消全部在途 chat，之后 chat 立即抛 {@link IllegalStateException}。 */
    @Override
    public void shutdown() {
        closed = true;
        cancelAll();
    }

    public boolean isClosed() {
        return closed;
    }

    /** 取消所有在途 chat：每个 chat() 都会及时返回并回调 onError(CancellationException)。 */
    public void cancelAll() {
        for (ChatRun run : activeRuns) {
            try {
                run.cancel();
            } catch (Exception ignored) {
            }
        }
    }

    /** 在途 chat 数（测试/诊断用）。 */
    public int activeChatCount() {
        return activeRuns.size();
    }

    /** 记录当前模型调用尝试是否流出过可见内容、是否已有成功进展。 */
    private static void trackAttempt(AgentEvent event, boolean[] attemptHadOutput, boolean[] progress) {
        if (event instanceof io.agentscope.core.event.ModelCallStartEvent) {
            attemptHadOutput[0] = false;
        } else if (event instanceof TextBlockDeltaEvent e) {
            if (e.getDelta() != null && !e.getDelta().isEmpty()) attemptHadOutput[0] = true;
        } else if (event instanceof ThinkingBlockDeltaEvent e) {
            if (e.getDelta() != null && !e.getDelta().isEmpty()) attemptHadOutput[0] = true;
        } else if (event instanceof io.agentscope.core.event.ToolCallStartEvent
                || event instanceof io.agentscope.core.event.ToolCallDeltaEvent
                || event instanceof io.agentscope.core.event.ToolCallEndEvent) {
            attemptHadOutput[0] = true;
        } else if (event instanceof ToolResultEndEvent) {
            attemptHadOutput[0] = true;
            progress[0] = true;
        } else if (event instanceof io.agentscope.core.event.ModelCallEndEvent) {
            progress[0] = true;
        } else if (event instanceof AgentResultEvent) {
            progress[0] = true;
        }
    }

    /** 可被取消打断的退避等待。 */
    private static void sleepCancellable(ChatRun run, long millis) {
        if (millis <= 0) return;
        long deadline = System.nanoTime() + millis * 1_000_000L;
        while (!run.cancelled) {
            long remainMs = (deadline - System.nanoTime()) / 1_000_000L;
            if (remainMs <= 0) return;
            try {
                Thread.sleep(Math.min(remainMs, 100L));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** 将 AgentScope 类型化事件翻译为 UI/扫描管理器关注的 {@link RuntimeEvent}。 */
    private static void translate(AgentEvent event, RuntimeEventListener listener) {
        if (event == null) {
            return;
        }
        if (event instanceof io.agentscope.core.event.ModelCallStartEvent) {
            listener.onEvent(RuntimeEvent.modelStart());
        } else if (event instanceof TextBlockDeltaEvent e) {
            String delta = e.getDelta();
            if (delta != null && !delta.isEmpty()) {
                listener.onEvent(RuntimeEvent.textDelta(delta));
            }
        } else if (event instanceof ThinkingBlockDeltaEvent e) {
            String delta = e.getDelta();
            if (delta != null && !delta.isEmpty()) {
                listener.onEvent(RuntimeEvent.thinking(delta));
            }
        } else if (event instanceof ToolCallStartEvent e) {
            com.ai.analyzer.util.AppLogBuffer.tool("ReActAgentRuntime", "调用工具: " + e.getToolCallName());
            listener.onEvent(RuntimeEvent.toolStart(e.getToolCallName(), null));
        } else if (event instanceof ToolResultEndEvent e) {
            boolean failed = e.getState() != ToolResultState.SUCCESS;
            com.ai.analyzer.util.AppLogBuffer.tool("ReActAgentRuntime",
                    e.getToolCallName() + " → " + (failed ? "失败" : "成功") + " (" + e.getState() + ")");
            listener.onEvent(RuntimeEvent.toolEnd(e.getToolCallName(), null, failed, -1));
        } else if (event instanceof io.agentscope.core.event.ModelCallEndEvent e) {
            io.agentscope.core.model.ChatUsage usage = e.getUsage();
            if (usage != null) {
                com.ai.analyzer.util.AppLogBuffer.debug("ReActAgentRuntime",
                        "model_call usage in=" + usage.getInputTokens()
                                + " out=" + usage.getOutputTokens()
                                + " cached=" + usage.getCachedTokens()
                                + " total=" + usage.getTotalTokens());
                listener.onEvent(RuntimeEvent.usage(
                        usage.getInputTokens(),
                        usage.getOutputTokens(),
                        usage.getCachedTokens(),
                        usage.getTotalTokens()));
            }
        } else if (event instanceof AgentResultEvent e) {
            Msg result = e.getResult();
            if (result != null) {
                String text = result.getTextContent();
                if (text != null && !text.isEmpty()) {
                    listener.onEvent(RuntimeEvent.replyEnd(text));
                }
            }
        }
        // 其余（HINT_BLOCK / MODEL_CALL_START 等）静默忽略
    }

    private static final class ReactiveStreamSession implements StreamSession {
        private final CompletableFuture<String> future;
        private final Runnable canceller;
        private final Duration timeout;
        private volatile boolean cancelled;

        ReactiveStreamSession(CompletableFuture<String> future, Runnable canceller, Duration timeout) {
            this.future = future;
            this.canceller = canceller;
            this.timeout = timeout;
        }

        @Override
        public void cancel() {
            if (cancelled) {
                return;
            }
            cancelled = true;
            canceller.run();
            future.cancel(true);
        }

        @Override
        public String awaitCompletion() throws InterruptedException {
            try {
                // 沿用与 blockLast 同一份预算；为 null（不限时）时 future.get() 无超时等待，
                // 仍可由 cancel() 打断。原来的硬编码 10 分钟是第二道隐形上限。
                return timeout != null
                        ? future.get(timeout.toMillis(), TimeUnit.MILLISECONDS)
                        : future.get();
            } catch (TimeoutException e) {
                cancel();
                throw new RuntimeException("流式输出超时（" + timeout.toMinutes() + "分钟）", e);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                throw new RuntimeException(cause != null ? cause : e);
            } catch (java.util.concurrent.CancellationException e) {
                return null;
            }
        }

        @Override
        public boolean isDone() {
            return future.isDone();
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private String agentName = "burp-passive-analyzer";
        private Model model;
        private String systemPrompt;
        private Toolkit toolkit;
        /** &lt;= 0 表示不限时。改默认为不限时：真实渗透 10 分钟必然不够，
         * 且原值全代码库无人覆盖，等于每次分析都被硬卡死。 */
        private long chatTimeoutMs = 0;
        private int maxIters = 15;
        private int streamMaxRetries = AgentScopeAgentRuntime.DEFAULT_STREAM_MAX_RETRIES;
        private long streamRetryBaseBackoffMs = AgentScopeAgentRuntime.DEFAULT_STREAM_RETRY_BASE_BACKOFF_MS;
        private long streamRetryMaxBackoffMs = AgentScopeAgentRuntime.DEFAULT_STREAM_RETRY_MAX_BACKOFF_MS;
        private List<io.agentscope.core.skill.repository.AgentSkillRepository> skillRepositories;

        /** 流式中途失败（已输出部分内容）的自动重试次数上限；0 关闭。 */
        public Builder streamMaxRetries(int streamMaxRetries) {
            this.streamMaxRetries = Math.max(0, streamMaxRetries);
            return this;
        }

        /** 流式重试退避：baseMs 起步指数翻倍，上限 maxMs。 */
        public Builder streamRetryBackoffMs(long baseMs, long maxMs) {
            this.streamRetryBaseBackoffMs = Math.max(0, baseMs);
            this.streamRetryMaxBackoffMs = Math.max(0, maxMs);
            return this;
        }

        public Builder agentName(String agentName) {
            this.agentName = agentName;
            return this;
        }

        public Builder model(Model model) {
            this.model = model;
            return this;
        }

        public Builder systemPrompt(String systemPrompt) {
            this.systemPrompt = systemPrompt;
            return this;
        }

        public Builder toolkit(Toolkit toolkit) {
            this.toolkit = toolkit;
            return this;
        }

        public Builder chatTimeoutMs(long chatTimeoutMs) {
            this.chatTimeoutMs = chatTimeoutMs;
            return this;
        }

        public Builder maxIters(int maxIters) {
            this.maxIters = maxIters;
            return this;
        }

        public Builder skillRepositories(List<io.agentscope.core.skill.repository.AgentSkillRepository> skillRepositories) {
            this.skillRepositories = skillRepositories;
            return this;
        }

        public ReActAgentRuntime build() {
            if (model == null) {
                throw new IllegalStateException("model is required");
            }
            return new ReActAgentRuntime(this);
        }
    }
}