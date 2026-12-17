package com.ai.analyzer.agent.runtime;

import com.ai.analyzer.util.AppLogBuffer;
import com.ai.analyzer.util.DebugContext;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.AgentResultEvent;
import io.agentscope.core.event.SubagentExposedEvent;
import io.agentscope.core.event.TextBlockDeltaEvent;
import io.agentscope.core.event.ThinkingBlockDeltaEvent;
import io.agentscope.core.event.ToolCallStartEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.message.AssistantMessage;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.SystemMessage;
import io.agentscope.core.message.ToolResultMessage;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.UserMessage;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelRegistry;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.memory.MemoryConfig;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;

import org.reactivestreams.Subscription;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@link AgentRuntime} 的 AgentScope Java 2.0 原生实现。
 *
 * <p>使用 AgentScope 的 {@link HarnessAgent} 作为底层执行引擎，
 * 通过 {@code streamEvents()} 获取类型化 {@link AgentEvent} 流并翻译为 {@link RuntimeEvent}。
 *
 * <h3>架构</h3>
 * <ul>
 *   <li>Active 模式 → {@link HarnessAgent}：交互式渗透测试，持久会话</li>
 *   <li>Passive 模式 → {@link HarnessAgent}：批量被动扫描，持久记忆 + 自动技能注入</li>
 * </ul>
 *
 * <h3>事件映射</h3>
 * AgentScope {@code AgentEvent} 子类 → {@link RuntimeEventType}：
 * <pre>
 *   TextBlockDeltaEvent      → TEXT_DELTA
 *   ThinkingBlockDeltaEvent  → THINKING
 *   ToolCallStartEvent       → TOOL_START
 *   ToolResultEndEvent       → TOOL_END（含成功/失败状态）
 *   AgentResultEvent         → REPLY_END
 *   SubagentExposedEvent     → SUBAGENT
 * </pre>
 */
public class AgentScopeAgentRuntime implements AgentRuntime {

    private static final String AGENT_NAME = "burp-ai-analyzer";

    /** ReAct 循环单轮默认上限：AgentScope 自带默认是 10，对渗透测试偏少 */
    public static final int DEFAULT_MAX_ITERS = 60;

    /** maxIters 合法下界；ReActAgent 要求 &gt; 0，传 0 会抛 IllegalArgumentException */
    public static final int MIN_MAX_ITERS = 1;

    /** 流式中途失败（已输出部分内容）的自动重试次数上限与退避参数。 */
    public static final int DEFAULT_STREAM_MAX_RETRIES = 4;
    public static final long DEFAULT_STREAM_RETRY_BASE_BACKOFF_MS = 2_000L;
    public static final long DEFAULT_STREAM_RETRY_MAX_BACKOFF_MS = 30_000L;

    private final Mode mode;
    private final Model model;
    private final String systemPrompt;
    private final Path workspacePath;
    private final Toolkit toolkit;
    private final long chatTimeoutMs;
    private final boolean disableFilesystemTools;
    private final boolean disableShellTool;
    private final boolean enablePlanMode;
    private final boolean enableTaskList;
    private final int maxContextTokens;
    /** ReAct 循环单轮上限。不设时用 AgentScope 默认 10——对渗透测试偏少，会导致 agent 提前收尾 */
    private final int maxIters;
    /** 文件沙箱开关：true=限制在工作区/project 根内；false=文件工具可读写任意路径（默认） */
    private final boolean sandboxEnabled;
    private final List<io.agentscope.core.skill.repository.AgentSkillRepository> skillRepositories;
    private final String agentName;
    private final Path stateWorkspacePath;
    private final boolean disableMemoryTools;
    private final boolean disableMemoryHooks;
    /** 上下文压缩的摘要提示词；null = AgentScope 默认（必须含 {messages} 占位符） */
    private final String compactionSummaryPrompt;
    /** 显式的 AgentScope 状态库目录（非默认项目）；null = Harness 默认（~/.agentscope/state 或 agentscope.state.home） */
    private final Path stateStoreDir;
    private final int streamMaxRetries;
    private final long streamRetryBaseBackoffMs;
    private final long streamRetryMaxBackoffMs;

    private volatile HarnessAgent harnessAgent;
    /** shutdown 后为 true：不再构建 agent、不再接受 chat（防止被复活成僵尸 agent） */
    private volatile boolean closed;
    private final AtomicReference<Subscription> currentSubscription = new AtomicReference<>();
    /** 当前轮次：chat 开始即登记，结束清除。cancelCurrent()/shutdown() 用它真正打断运行中的轮次 */
    private final AtomicReference<ChatRun> activeRun = new AtomicReference<>();

    /**
     * 一轮 chat 的取消控制。
     *
     * <p>致命缺陷回归（实测）：只 cancel 上游订阅时，Reactor 不会向下游发任何终止信号，
     * {@code blockLast()} 永久挂死——停止/切项目/shutdown 都无法让 chat 返回，chatLock 也永不释放。
     * 现在每轮的事件流都接 {@code takeUntilOther(cancelSignal)}：取消时发信号，
     * takeUntilOther 负责取消上游并让下游 complete，blockLast 随即返回。
     */
    private static final class ChatRun {
        final CompletableFuture<String> future = new CompletableFuture<>();
        final reactor.core.publisher.Sinks.One<Boolean> cancelSignal = reactor.core.publisher.Sinks.one();
        volatile boolean cancelled;
        /** 当前这次模型调用是否已经流出过可见内容（决定中途错误能否走运行时重试兜底） */
        volatile boolean attemptHadOutput;
        /** 上次失败后是否已有进展（模型调用/工具执行成功），用于重置连续失败计数 */
        volatile boolean progressSinceRetry;

        void cancel() {
            cancelled = true;
            cancelSignal.tryEmitValue(Boolean.TRUE);
            future.cancel(true);
        }

        boolean isCancelled() {
            return cancelled || future.isCancelled();
        }
    }
    /** 串行化 chat：同一 HarnessAgent 不能被并发驱动；用独立锁而不是 synchronized(this)，
     *  使 shutdown/resetSession 不必等待整轮对话结束（否则 EDT 上的设置操作会卡死）。 */
    private final java.util.concurrent.locks.ReentrantLock chatLock = new java.util.concurrent.locks.ReentrantLock();
    private final Object agentBuildLock = new Object();
    private volatile RequireConfirmHandler confirmHandler;
    /** 累积 ToolCallDeltaEvent 的部分参数字符串，key=toolCallId，在 ToolCallEndEvent 或 ToolResultStartEvent 时取用 */
    private final java.util.concurrent.ConcurrentHashMap<String, StringBuilder> toolCallArgBuffers = new java.util.concurrent.ConcurrentHashMap<>();
    /** 已完成的工具参数摘要（key=toolCallId），供 TOOL_END 补参数上下文 */
    private final java.util.concurrent.ConcurrentHashMap<String, String> pendingToolArgs = new java.util.concurrent.ConcurrentHashMap<>();
    /** 工具输出累积（key=toolCallId）：ToolResultTextDeltaEvent 流式拼接到 ToolResultEndEvent，
     *  让 UI 的工具行能折叠展示完整输出（用户要求：输出跟参数一样可点开看）。 */
    private final java.util.concurrent.ConcurrentHashMap<String, StringBuilder> toolResultBuffers = new java.util.concurrent.ConcurrentHashMap<>();
    /** 最近一次 interject 是否已被本轮消费（AgentResultEvent INTERRUPTED 收尾） */
    private volatile boolean interjectConsumed;
    /** 当前运行轮的 sessionId（chat 入口设置，interject 需要 slotKey(userId, sessionId) 定位会话槽） */
    private volatile String currentInterjectSessionId;
    /**
     * 待送入的插话队列：interrupt(Msg) 只会让本轮以 INTERRUPTED 收尾，
     * AgentScope 不会把消息写进会话状态（实测 2026-11，probe6/7）。
     * 收尾后由 chat 循环把队列内容作为下一轮输入，模型才能真正看到。
     */
    private final java.util.concurrent.ConcurrentLinkedQueue<String> pendingInterjections =
            new java.util.concurrent.ConcurrentLinkedQueue<>();

    private AgentScopeAgentRuntime(Builder builder) {
        this.mode = builder.mode;
        this.model = builder.model;
        this.systemPrompt = builder.systemPrompt;
        this.workspacePath = builder.workspacePath;
        this.toolkit = builder.toolkit;
        this.chatTimeoutMs = builder.chatTimeoutMs;
        this.disableFilesystemTools = builder.disableFilesystemTools;
        this.disableShellTool = builder.disableShellTool;
        this.enablePlanMode = builder.enablePlanMode;
        this.enableTaskList = builder.enableTaskList;
        this.maxContextTokens = builder.maxContextTokens;
        this.maxIters = builder.maxIters;
        this.sandboxEnabled = builder.sandboxEnabled;
        this.skillRepositories = builder.skillRepositories;
        this.agentName = builder.agentName;
        this.stateWorkspacePath = builder.stateWorkspacePath;
        this.disableMemoryTools = builder.disableMemoryTools;
        this.disableMemoryHooks = builder.disableMemoryHooks;
        this.compactionSummaryPrompt = builder.compactionSummaryPrompt;
        this.stateStoreDir = builder.stateStoreDir;
        this.streamMaxRetries = builder.streamMaxRetries;
        this.streamRetryBaseBackoffMs = builder.streamRetryBaseBackoffMs;
        this.streamRetryMaxBackoffMs = builder.streamRetryMaxBackoffMs;
    }

    /**
     * 单次 agent 运行的整体墙钟预算；{@code <= 0} 表示不限时（仍可由取消信号打断）。
     *
     * <p>曾经默认 10 分钟且全代码库无人覆盖，真实渗透里读快照/跑脚本必然超限，
     * 流会整条断在「Timeout on blocking read for 600000000000 NANOSECONDS」。
     */
    private java.time.Duration timeout() {
        return chatTimeoutMs > 0 ? java.time.Duration.ofMillis(chatTimeoutMs) : null;
    }

    /**
     * 设置用户确认回调（HITL）。ASK 决策（如 plan_exit 请求批准）会调用它，
     * 未设置时自动拒绝（安全默认）。
     */
    public void setRequireConfirmHandler(RequireConfirmHandler handler) {
        this.confirmHandler = handler;
    }

    // ---- AgentRuntime implementation ----

    @Override
    public StreamSession chat(String userMessage, String sessionId, RuntimeEventListener listener) {
        return chat(List.of(com.ai.analyzer.agent.runtime.ChatMessage.user(userMessage)), sessionId, listener);
    }

    /**
     * 取消当前正在运行的一轮（供「停止」按钮/新会话/设置重建使用）。
     *
     * <p>历史 bug：chat() 是同步的（内部 blockLast 直到整轮结束才返回），调用方
     * （AgentApiClient）在 chat 返回后才拿到 session 句柄并赋给 currentSession——
     * 运行期间它永远是 null，cancelStreaming()/interject() 的「句柄非空」判断
     * 永远不通过，取消等于空操作。正确做法是在轮次开始时（本方法）直接取消
     * 运行中的订阅与 future，不依赖调用方持有句柄。
     *
     * @return true 表示有正在运行的轮次且已发出取消
     */
    public boolean cancelCurrent() {
        ChatRun run = activeRun.get();
        if (run == null || run.future.isDone()) {
            return false;
        }
        run.cancel();
        return true;
    }

    /** 当前是否有一轮 chat 正在运行（已登记未结束）。插话据此判定可投递。 */
    public boolean isChatActive() {
        ChatRun run = activeRun.get();
        return run != null && !run.future.isDone();
    }

    public boolean isClosed() {
        return closed;
    }

    /**
     * 同步执行一轮 agent 会话。
     *
     * <p>用 {@link #chatLock} 串行化：本实现共享单个 {@link HarnessAgent} 与单个
     * {@link #currentSubscription}，并发调用会互相覆盖订阅（取消 A 却取消 B）并并发操作
     * 同一 HarnessAgent 的状态存储。注意不要改回 {@code synchronized(this)}——
     * {@link #shutdown()} 会在 EDT 的设置操作中被调用，持有实例锁会把整轮对话时长
     * 转嫁给 Swing 线程。
     */
    @Override
    public StreamSession chat(List<com.ai.analyzer.agent.runtime.ChatMessage> messages,
                              String sessionId,
                              RuntimeEventListener listener) {
        if (closed) {
            throw new IllegalStateException("AgentScopeAgentRuntime 已关闭");
        }
        chatLock.lock();
        try {
            if (closed) {
                throw new IllegalStateException("AgentScopeAgentRuntime 已关闭");
            }
            return chatLocked(messages, sessionId, listener);
        } finally {
            chatLock.unlock();
        }
    }

    private StreamSession chatLocked(List<com.ai.analyzer.agent.runtime.ChatMessage> messages,
                                     String sessionId,
                                     RuntimeEventListener listener) {
        ChatRun run = new ChatRun();
        activeRun.set(run);
        try {
            return chatLockedInner(messages, sessionId, listener, run);
        } finally {
            activeRun.compareAndSet(run, null);
            currentSubscription.set(null);
            // 每轮的工具缓冲都是轮内状态：取消/出错时未配对的条目不能泄漏到下一轮
            toolCallArgBuffers.clear();
            pendingToolArgs.clear();
            toolResultBuffers.clear();
        }
    }

    private StreamSession chatLockedInner(List<com.ai.analyzer.agent.runtime.ChatMessage> messages,
                                          String sessionId,
                                          RuntimeEventListener listener,
                                          ChatRun run) {
        CompletableFuture<String> future = run.future;
        String userId = System.getProperty("user.name", "burp-user");
        // interject 需要 (userId, sessionId) 定位会话槽位
        currentInterjectSessionId = sessionId;
        // 上一轮结束后残留的插话（UI 与 worker 状态的竞态窗口里入队，但没有后续 INTERRUPTED
        // 收尾去投递）不能带进新一轮：新一轮有明确的用户输入，旧插话已失去时机
        pendingInterjections.clear();

        List<Msg> asMessages = toAgentScopeMessages(messages);
        RuntimeContext ctx = RuntimeContext.builder()
                .sessionId(sessionId)
                .userId(userId)
                .build();

        AgentScopeStreamSession session = new AgentScopeStreamSession(future, run::cancel, timeout());

        try {
            // 清理该会话残留的挂起确认状态：上一次运行若在 ASKING 状态中途结束，
            // 状态会持久化到 (agentId, sessionId)，导致新请求启动即报
            // "Agent is paused for human-in-the-loop confirmation"。
            clearPendingConfirmationState(sessionId);

            // HITL 循环：agent 遇到 ASK 决策（如 plan_exit）时会暂停并发起确认，
            // 我们在收集到待确认工具调用后询问用户，用 ConfirmResult 恢复 agent，
            // 直到一次完整执行流程结束（或用户取消/出错）。
            // 插话（interject）复用同一循环：本轮 INTERRUPTED 收尾后，把队列里的
            // 人类消息作为下一轮输入送入（AgentScope 不会替我们持久化它）。
            List<Msg> currentMessages = asMessages;
            int consecutiveFailures = 0;
            boolean finalFailureReported = false;
            while (!run.isCancelled()) {
                List<io.agentscope.core.message.ToolUseBlock> pendingConfirm = new java.util.ArrayList<>();
                interjectConsumed = false;
                run.progressSinceRetry = false;
                reactor.core.publisher.Flux<AgentEvent> stream =
                        buildEventStream(currentMessages, ctx, listener, run, pendingConfirm);
                // blockLast(Duration) 内部直接调 timeout.toNanos()，传 null 会 NPE；
                // 不限时时必须用无参重载（仍可经订阅取消打断）。
                Throwable streamError = null;
                try {
                    if (timeout() != null) {
                        stream.blockLast(timeout());
                    } else {
                        stream.blockLast();
                    }
                } catch (Throwable t) {
                    streamError = t;
                }

                if (run.isCancelled()) {
                    break;
                }

                if (streamError != null) {
                    if (run.progressSinceRetry) {
                        consecutiveFailures = 0;
                    }
                    // AgentScope 的模型级重试（ModelUtils.applyTimeoutAndRetry）只在
                    // 首个可见内容之前生效；已经吐出过 thinking/text/tool_call 增量后的
                    // 中途断流（SSE 读超时、连接重置等）会被直接放弃，必须由这里兜底：
                    // 回滚本次未完成的模型调用输出，复用已持久化会话状态自动重试。
                    boolean canRetry = streamMaxRetries > 0
                            && consecutiveFailures < streamMaxRetries
                            && run.attemptHadOutput
                            && !finalFailureReported
                            && StreamRetryPolicy.isRetryable(streamError);
                    if (canRetry) {
                        consecutiveFailures++;
                        long backoff = StreamRetryPolicy.backoffMs(consecutiveFailures,
                                streamRetryBaseBackoffMs, streamRetryMaxBackoffMs);
                        String reason = StreamRetryPolicy.describe(streamError);
                        String notice = "第 " + consecutiveFailures + "/" + streamMaxRetries
                                + " 次自动重试：" + reason;
                        AppLogBuffer.info("AgentScopeAgentRuntime",
                                "流式请求中断，将回滚本次未完成输出并自动重试（等待 " + backoff + "ms）: " + notice);
                        DebugContext.log("AgentScopeAgentRuntime", "stream_retry",
                                Map.of("attempt", String.valueOf(consecutiveFailures),
                                        "max", String.valueOf(streamMaxRetries),
                                        "backoffMs", String.valueOf(backoff),
                                        "error", reason));
                        listener.onEvent(RuntimeEvent.retrying(notice));
                        // 失败尝试里未配对的流式缓冲不能泄漏进下一次尝试
                        toolCallArgBuffers.clear();
                        pendingToolArgs.clear();
                        toolResultBuffers.clear();
                        sleepCancellable(run, backoff);
                        if (run.isCancelled()) {
                            break;
                        }
                        // 复用 AgentScope 已持久化的会话状态继续：空消息列表不会重复注入输入，
                        // 之前已完成的工具调用/结果保持不变，失败的模型调用输出未进入会话状态。
                        currentMessages = List.of();
                        continue;
                    }
                    listener.onEvent(RuntimeEvent.error(streamError));
                    listener.onError(streamError);
                    future.completeExceptionally(streamError);
                    finalFailureReported = true;
                    break;
                }

                // 插话收尾：把待送入的人类消息作为下一轮输入（等待用户可能还想补充的短暂窗口不需要，
                // 队列在收尾瞬间已冻结），只有队列非空才继续
                String queued;
                if (interjectConsumed && (queued = pendingInterjections.poll()) != null) {
                    StringBuilder combined = new StringBuilder(queued);
                    while ((queued = pendingInterjections.poll()) != null) {
                        combined.append("\n\n").append(queued);
                    }
                    // 上一轮 INTERRUPTED 只是让模型收尾，整体运行并未结束：先告知上层
                    // “已恢复执行”，否则消费者会把它永久当成本次运行被中断收尾，
                    // 正常完成时也不触发轮末整理（Loop 因此永远不继续）。
                    listener.onEvent(RuntimeEvent.resumed());
                    // 在途工具（如 300s curl）会继续跑到自身超时/完成，interrupt 只能收尾本轮
                    // 模型循环——补投轮要等它们释放。明确告知监听者，避免「插话后像死了一样」
                    // 的静默窗口（实测：插话打断长工具后 1~2 分钟才进入补投轮）。
                    listener.onEvent(RuntimeEvent.textDelta(
                            "\n[已收到插话，等待在途工具释放后作为下一轮输入…]\n"));
                    currentMessages = List.of(Msg.builder()
                            .name("user")
                            .role(MsgRole.USER)
                            .textContent("【用户插话】" + combined)
                            .build());
                    continue;
                }

                if (pendingConfirm.isEmpty()) {
                    break;
                }

                // agent 暂停等待确认：询问用户（无回调时自动拒绝，安全默认）
                String summary = buildConfirmSummary(pendingConfirm);
                boolean approved = confirmHandler != null
                        && confirmHandler.confirm("permission_ask", summary);

                List<io.agentscope.core.event.ConfirmResult> results = pendingConfirm.stream()
                        .map(t -> new io.agentscope.core.event.ConfirmResult(approved, t))
                        .toList();
                java.util.Map<String, Object> meta = new java.util.HashMap<>();
                meta.put(Msg.METADATA_CONFIRM_RESULTS, results);
                currentMessages = List.of(Msg.builder()
                        .name("user")
                        .role(MsgRole.USER)
                        .textContent(approved ? "approved" : "denied")
                        .metadata(meta)
                        .build());
            }
            if (!finalFailureReported) {
                future.complete(null);
            }
        } catch (Exception e) {
            // 用户/设置变更触发的取消不应作为错误上报（重复报错会误导用户）；
            // doOnError 已经上报过的异常也不再重复上报
            if (!run.isCancelled() && !future.isDone()) {
                listener.onEvent(RuntimeEvent.error(e));
                listener.onError(e);
            }
            future.completeExceptionally(e);
        }

        return session;
    }

    /**
     * 清理指定会话残留的挂起确认状态（ASKING）。
     *
     * <p>AgentScope 会把 agent 的会话状态（含待确认的工具调用）持久化到 state store，
     * 若上一次运行在 ASKING 状态中途结束（取消/出错），新请求启动时 agent 会直接继承
     * 该挂起状态并立即报 "paused for human-in-the-loop confirmation"，导致无法继续。
     * 这里在新会话开始前清掉 (agentId, sessionId) 的残留状态。
     */
    private void clearPendingConfirmationState(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return;
        try {
            HarnessAgent agent = getOrCreateHarnessAgent();
            io.agentscope.core.state.AgentStateStore store = agent.getStateStore();
            if (store != null && store.exists(agent.getAgentId(), sessionId)) {
                store.delete(agent.getAgentId(), sessionId);
                DebugContext.log("AgentScopeAgentRuntime", "cleared_stale_confirm_state",
                        java.util.Map.of("session", sessionId));
            }
        } catch (Exception e) {
            DebugContext.log("AgentScopeAgentRuntime", "clear_stale_confirm_state_failed",
                    java.util.Map.of("error", e.getMessage() != null ? e.getMessage() : ""));
        }
    }

    /**
     * 生成待确认工具调用的可读摘要（工具名 + 参数摘要，限长）。
     */
    private String buildConfirmSummary(List<io.agentscope.core.message.ToolUseBlock> pending) {
        StringBuilder sb = new StringBuilder();
        for (io.agentscope.core.message.ToolUseBlock block : pending) {
            if (sb.length() > 0) sb.append("\n");
            sb.append("工具: ").append(block.getName());
            try {
                String input = String.valueOf(block.getInput());
                if (input.length() > 200) input = input.substring(0, 200) + "…";
                if (!"null".equals(input) && !input.isEmpty()) {
                    sb.append("\n  参数: ").append(input);
                }
            } catch (Exception ignored) {}
        }
        return sb.toString();
    }

    @Override
    public void shutdown() {
        closed = true;
        // 先让在途轮次返回（takeUntilOther 信号），再关 agent
        ChatRun run = activeRun.get();
        if (run != null) {
            run.cancel();
        }
        Subscription sub = currentSubscription.getAndSet(null);
        if (sub != null) {
            sub.cancel();
        }
        // 不取 agentBuildLock（构建可能很久，调用方可能是 EDT）；构建线程在发布前复查 closed
        HarnessAgent agent = harnessAgent;
        harnessAgent = null;
        if (agent != null) {
            // 空闲时同步 close（「新会话」随后要立刻 purge 文件，Windows 下句柄未释放会删不掉）；
            // 对话进行中则不能等锁（调用方可能是 EDT），交给守护线程异步关闭。
            if (chatLock.tryLock()) {
                try {
                    agent.close();
                } catch (Exception ignored) {
                } finally {
                    chatLock.unlock();
                }
            } else {
                Thread closer = new Thread(() -> {
                    try {
                        agent.close();
                    } catch (Exception ignored) {
                    }
                }, "harness-agent-close");
                closer.setDaemon(true);
                closer.start();
            }
        }
    }

    /**
     * 删除某个会话的持久上下文（删除会话用）；其它会话不受影响。
     *
     * <p>实测 2.0.5 的落盘布局（userId = {@code user.name}）：
     * <ul>
     *   <li>状态库：{@code <stateStore>/<userId>/<sessionId>/agent_state.json}——状态库把 userId 当作
     *       第一级键，所以这里按 (userId, sessionId) 删除（注意 chat 入口的挂起确认清理用的是
     *       (agentId, sessionId)，对状态库是 no-op，那是刻意保留的：改成 userId 会每轮清空上下文）；</li>
     *   <li>会话转录：{@code <harnessWs>/<userId>/agents/<agentName>/sessions/<sid>.jsonl|.log.jsonl}；</li>
     *   <li>事件日志：{@code <harnessWs>/<userId>/default/<agentName>/<sid>/}。</li>
     * </ul>
     */
    public boolean deleteSessionState(String sessionId) {
        if (sessionId == null || sessionId.isBlank() || closed) return false;
        if (sessionId.contains("/") || sessionId.contains("\\") || sessionId.contains("..")) return false;
        boolean deleted = false;
        String userId = System.getProperty("user.name", "burp-user");
        try {
            HarnessAgent agent = getOrCreateHarnessAgent();
            io.agentscope.core.state.AgentStateStore store = agent.getStateStore();
            if (store != null && store.exists(userId, sessionId)) {
                store.delete(userId, sessionId);
                deleted = true;
            }
            // 内存缓存里可能还留着该会话：清缓存，其余会话下次从状态库重新加载
            try {
                agent.clearStateCache();
            } catch (Exception ignored) {
            }
        } catch (Exception e) {
            DebugContext.log("AgentScopeAgentRuntime", "delete_session_state_failed",
                    java.util.Map.of("error", String.valueOf(e.getMessage())));
        }
        Path harnessWs = resolveEffectiveWorkspace(stateWorkspacePath != null ? stateWorkspacePath : workspacePath)
                .resolve(userId);
        Path sessions = harnessWs.resolve("agents").resolve(agentName).resolve("sessions");
        for (Path p : List.of(sessions.resolve(sessionId + ".jsonl"), sessions.resolve(sessionId + ".log.jsonl"),
                harnessWs.resolve("default").resolve(agentName).resolve(sessionId))) {
            if (Files.exists(p)) {
                deleteRecursivelyQuietly(p);
                deleted = true;
            }
        }
        return deleted;
    }

    /**
     * 清理本 agent 的全部持久状态与长期记忆（不可恢复，仅供「清空记忆」类操作）：
     * 释放 agent 并删除 {@code .agents/<role>}（非侧栏）或侧栏的 MEMORY.md/memory/agents/&lt;name&gt;。
     * <b>注意</b>：会删除该角色的所有会话转录；「新会话」只应换 sessionId，不要调用本方法。
     * 调用后运行时进入关闭状态，调用方需重建。
     */
    public void resetSession() {
        // 官方状态清理 API（AgentScope 2.0.1+）：清掉 HarnessAgent 的内存状态缓存
        // （挂起确认 ASKING、工具参数缓冲、会话上下文等），比只“置空重建”更彻底；
        // clearContext(agentId, sessionId) 的参数语义未经验证，这里只用无参全量缓存清理。
        try {
            HarnessAgent agent = harnessAgent;
            if (agent != null) {
                agent.clearStateCache();
            }
        } catch (Exception ignored) {
            // 缓存清理失败不阻断：下方仍会置空重建 + 清理 workspace 记忆
        }
        shutdown();
        if (stateWorkspacePath != null) {
            // 角色独立状态目录：只清自己的 memory/session，不碰共享文件工作区
            deleteRecursivelyQuietly(resolveEffectiveWorkspace(stateWorkspacePath));
        } else {
            // SIDEBAR 分支：三个 agent 共用 <workspace>/<user.name> 作为文件工具根
            // （ACTIVE/ORGANIZER 的 eviction 落盘也在里面），绝不能整目录删除。
            // 侧栏的「新会话」只清自己的会话状态与记忆：memory/ 与 MEMORY.md 归侧栏独有，
            // agents/<agentName> 按 agent 名隔离；large_tool_results 留给所有 agent 共用。
            Path workspace = resolveEffectiveWorkspace(workspacePath);
            Path fileRoot = resolveFileToolRoot(workspacePath);
            deleteRecursivelyQuietly(fileRoot.resolve("MEMORY.md"));
            deleteRecursivelyQuietly(fileRoot.resolve("memory"));
            deleteRecursivelyQuietly(workspace.resolve("agents").resolve(agentName));
        }
        DebugContext.log("AgentScopeAgentRuntime", "session_reset",
                java.util.Map.of("mode", mode != null ? mode.name() : "", "agent", agentName));
    }

    /**
     * 清理 workspace 中由 HarnessAgent 写入的持久会话/记忆状态。
     *
     * <p>之前的「新会话」只重建了 Java 对象，但 workspace 下的
     * {@code <user>/MEMORY.md}、{@code <user>/memory/}、{@code agents/burp-ai-analyzer/}
     * 仍然保留，新的 agent 一初始化就把这些长期记忆重新加载回来，导致
     * 用户点击「新会话」后依然带着旧上下文继续跑。
     */
    /**
     * 有效工作区根：配置了 workplace 时即配置值；未配置时复刻 HarnessAgent.resolveDefaultWorkspace()
     * 的回退链（agentscope.workspace 属性 → AGENTSCOPE_WORKSPACE 环境变量 → user.dir/.agentscope/workspace），
     * 保证与 Harness 内部实际使用的 workspace 始终一致。
     */
    public static Path resolveEffectiveWorkspace(Path workspacePath) {
        if (workspacePath != null) return workspacePath;
        String prop = System.getProperty("agentscope.workspace");
        if (prop != null && !prop.isBlank()) return Path.of(prop.strip());
        String env = System.getenv("AGENTSCOPE_WORKSPACE");
        if (env != null && !env.isBlank()) return Path.of(env.strip());
        return Path.of(System.getProperty("user.dir")).resolve(".agentscope/workspace");
    }

    /**
     * 文件工具实际根：workspace + 用户命名空间层。
     *
     * <p>相对路径经 {@code LocalFilesystem.applyNamespacePrefix} 后都落在这里；
     * shell 默认 cwd（LocalFilesystemSpec.project → shellCwd）也对齐到它，
     * 避免「模型写出的文件」与「execute 的默认工作目录」分属两棵树。
     */
    public static Path resolveFileToolRoot(Path workspacePath) {
        return resolveEffectiveWorkspace(workspacePath)
                .resolve(System.getProperty("user.name", "burp-user"));
    }

    
    private static void deleteRecursivelyQuietly(Path path) {
        if (path == null || !Files.exists(path)) return;
        try {
            Files.walkFileTree(path, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                    Files.deleteIfExists(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (Exception ignored) {
            // 新会话应尽力清理，不因单个文件删除失败中断主流程
        }
    }

    // ---- Event stream ----

    private reactor.core.publisher.Flux<AgentEvent> buildEventStream(
            List<Msg> messages,
            RuntimeContext ctx,
            RuntimeEventListener listener,
            ChatRun run,
            List<io.agentscope.core.message.ToolUseBlock> pendingConfirm) {

        reactor.core.publisher.Flux<AgentEvent> flux;
        switch (mode) {
            case ACTIVE, PASSIVE -> {
                HarnessAgent agent = getOrCreateHarnessAgent();
                flux = agent.streamEvents(messages, ctx);
            }
            default -> throw new IllegalStateException("Unknown mode: " + mode);
        }

        return flux
                .doOnSubscribe(sub -> currentSubscription.set(sub))
                .doOnNext(event -> {
                    if (!run.isCancelled()) {
                        trackAttemptState(event, run);
                        dispatchAgentScopeEvent(event, listener, pendingConfirm);
                    }
                })
                // 取消信号：取消上游并让下游 complete，blockLast 立即返回（见 ChatRun）
                .takeUntilOther(run.cancelSignal.asMono())
                .doOnComplete(() -> {
                    currentSubscription.set(null);
                    // HITL 暂停轮次也会 complete：只有没有待确认调用时才是整轮会话结束
                    if (pendingConfirm.isEmpty() && !run.isCancelled()) {
                        listener.onComplete();
                    }
                })
                .doOnError(error -> {
                    currentSubscription.set(null);
                    // 错误继续向下游传播给 blockLast，由 chatLockedInner 统一决定
                    // 自动重试（回滚本次尝试）还是最终失败上报。
                });
    }

    /** 记录当前模型调用尝试的状态：是否流出过可见内容、是否已有成功进展。 */
    private static void trackAttemptState(AgentEvent event, ChatRun run) {
        if (event instanceof io.agentscope.core.event.ModelCallStartEvent) {
            run.attemptHadOutput = false;
        } else if (event instanceof TextBlockDeltaEvent e) {
            if (e.getDelta() != null && !e.getDelta().isEmpty()) run.attemptHadOutput = true;
        } else if (event instanceof ThinkingBlockDeltaEvent e) {
            if (e.getDelta() != null && !e.getDelta().isEmpty()) run.attemptHadOutput = true;
        } else if (event instanceof io.agentscope.core.event.ToolCallStartEvent
                || event instanceof io.agentscope.core.event.ToolCallDeltaEvent
                || event instanceof io.agentscope.core.event.ToolCallEndEvent) {
            run.attemptHadOutput = true;
        } else if (event instanceof ToolResultEndEvent) {
            run.attemptHadOutput = true;
            run.progressSinceRetry = true;
        } else if (event instanceof io.agentscope.core.event.ModelCallEndEvent) {
            run.progressSinceRetry = true;
        } else if (event instanceof AgentResultEvent) {
            run.progressSinceRetry = true;
        }
    }

    /** 可被取消打断的退避等待（用于流式重试间隔）。 */
    private static void sleepCancellable(ChatRun run, long millis) {
        if (millis <= 0) return;
        long deadline = System.nanoTime() + millis * 1_000_000L;
        while (!run.isCancelled()) {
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

    /**
     * 将 AgentScope {@link AgentEvent} 翻译为 {@link RuntimeEvent} 并投递给 listener。
     *
     * <p>使用 instanceof 模式匹配（Java 21）分派具体事件类型。
     */
    private void dispatchAgentScopeEvent(AgentEvent event, RuntimeEventListener listener,
            List<io.agentscope.core.message.ToolUseBlock> pendingConfirm) {
        if (event == null) return;

        if (event instanceof io.agentscope.core.event.ModelCallStartEvent) {
            // 每次模型调用开始都通知上层打检查点：若本次调用中途失败并触发 RETRYING，
            // 消费方只回滚本次调用尚未完成的输出，之前已成功的工具/文本保持不动。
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
            // 不按增量写 Debug 日志（会刷屏上千条）；思考内容已通过 RuntimeEvent 送到 UI
        } else if (event instanceof io.agentscope.core.event.ToolCallDeltaEvent e) {
            // 累积流式的工具调用参数
            toolCallArgBuffers.computeIfAbsent(e.getToolCallId(), k -> new StringBuilder())
                    .append(e.getDelta() != null ? e.getDelta() : "");
        } else if (event instanceof io.agentscope.core.event.ToolCallEndEvent e) {
            // 工具调用参数完成：从 buffer 取出并重置，以便 ToolResultStartEvent 取用
            StringBuilder buf = toolCallArgBuffers.remove(e.getToolCallId());
            String args = buf != null ? buf.toString() : "";
            // 参数完整投递给 UI（用户明确要求：工具行显示完整参数，不要省略号）。
            // 日志面板是另一路（AppLogBuffer 自带 6000 字符上限），此处不受影响。
            if (e.getToolCallName() != null) {
                String fullArgs = args.isBlank() || "{}".equals(args) ? "" : args;
                if (!fullArgs.isEmpty()) {
                    AppLogBuffer.tool("AgentScopeAgentRuntime", e.getToolCallName() + " 参数: " + fullArgs);
                }
                pendingToolArgs.put(e.getToolCallId(), fullArgs);
                listener.onEvent(RuntimeEvent.toolStart(e.getToolCallName(), fullArgs));
            }
        } else if (event instanceof ToolCallStartEvent e) {
            AppLogBuffer.tool("AgentScopeAgentRuntime", "调用工具: " + e.getToolCallName());
            // 参数此时通常还在流式累积（ToolCallDeltaEvent），先投递空参数的开始事件，
            // ToolCallEndEvent 会带完整参数再投一次（UI 端按工具名更新同一行）
            listener.onEvent(RuntimeEvent.toolStart(e.getToolCallName(), ""));
            DebugContext.log("AgentScopeAgentRuntime", "tool_start", Map.of("tool", e.getToolCallName()));
        } else if (event instanceof io.agentscope.core.event.ToolResultTextDeltaEvent e) {
            // 工具输出流式累积（text 通道）；data 通道（二进制/结构化）不进 UI
            if (e.getToolCallId() != null && e.getDelta() != null && !e.getDelta().isEmpty()) {
                toolResultBuffers.computeIfAbsent(e.getToolCallId(), k -> new StringBuilder())
                        .append(e.getDelta());
            }
        } else if (event instanceof ToolResultEndEvent e) {
            boolean failed = e.getState() != ToolResultState.SUCCESS;
            AppLogBuffer.tool("AgentScopeAgentRuntime",
                    e.getToolCallName() + " → " + (failed ? "失败" : "成功") + " (" + e.getState() + ")");
            StringBuilder outBuf = e.getToolCallId() != null ? toolResultBuffers.remove(e.getToolCallId()) : null;
            if (e.getToolCallId() != null) {
                pendingToolArgs.remove(e.getToolCallId());
                toolCallArgBuffers.remove(e.getToolCallId());
            }
            String output = outBuf != null ? outBuf.toString() : "";
            listener.onEvent(RuntimeEvent.toolEnd(e.getToolCallName(), output, failed, -1));
            DebugContext.log("AgentScopeAgentRuntime", "tool_end", Map.of("tool", e.getToolCallName(), "state", String.valueOf(e.getState())));
        } else if (event instanceof io.agentscope.core.event.ModelCallEndEvent e) {
            io.agentscope.core.model.ChatUsage usage = e.getUsage();
            if (usage != null) {
                com.ai.analyzer.util.AppLogBuffer.debug("AgentScopeAgentRuntime",
                        "model_call usage in=" + usage.getInputTokens()
                                + " out=" + usage.getOutputTokens()
                                + " cached=" + usage.getCachedTokens()
                                + " total=" + usage.getTotalTokens());
                listener.onEvent(RuntimeEvent.usage(
                        usage.getInputTokens(),
                        usage.getOutputTokens(),
                        usage.getCachedTokens(),
                        usage.getTotalTokens()));
                DebugContext.log("AgentScopeAgentRuntime", "usage",
                        Map.of("input", String.valueOf(usage.getInputTokens()),
                                "output", String.valueOf(usage.getOutputTokens()),
                                "total", String.valueOf(usage.getTotalTokens())));
            }
        } else if (event instanceof AgentResultEvent e) {
            Msg result = e.getResult();
            boolean interrupted = result != null
                    && result.getGenerateReason() == io.agentscope.core.message.GenerateReason.INTERRUPTED;
            if (interrupted) {
                // 用户插话（interject）触发的收尾：AgentScope 合成
                // "I noticed that you have interrupted me…" 并结束本轮。
                // 必须向监听者标记，否则上层会把这轮当作正常完成去触发整理 agent。
                listener.onEvent(RuntimeEvent.interrupted(
                        result.getTextContent() == null ? "" : result.getTextContent()));
                interjectConsumed = true;
            } else if (result != null) {
                String text = result.getTextContent();
                if (text != null && !text.isEmpty()) {
                    listener.onEvent(RuntimeEvent.replyEnd(text));
                }
            }
            DebugContext.log("AgentScopeAgentRuntime", "agent_result", Map.of(
                    "hasResult", String.valueOf(result != null),
                    "interrupted", String.valueOf(interrupted)));
        } else if (event instanceof SubagentExposedEvent e) {
            listener.onEvent(RuntimeEvent.subagent(
                    e.getLabel() != null ? e.getLabel() : e.getSubagentId(), null));
            DebugContext.log("AgentScopeAgentRuntime", "subagent_exposed", Map.of("label", e.getLabel() != null ? e.getLabel() : "null"));
        } else if (event instanceof io.agentscope.core.event.RequireUserConfirmEvent e) {
            // ASK 决策：agent 暂停等待确认（如 plan_exit 或敏感工具调用）。
            // 无论是否计划模式都要收集并回复 ConfirmResult，否则 agent 会卡在 ASKING 状态；
            // 批准与否由 confirmHandler 决定（普通模式自动批准，计划模式也已改为自动批准）。
            List<io.agentscope.core.message.ToolUseBlock> pending = e.getToolCalls();
            if (pending != null && !pending.isEmpty()) {
                pendingConfirm.addAll(pending);
            }
            DebugContext.log("AgentScopeAgentRuntime", "require_user_confirm",
                    Map.of("count", String.valueOf(pendingConfirm.size())));
        }
        // 其他事件类型（MODEL_CALL_START/END, AGENT_START/END, HINT_BLOCK 等）静默忽略
    }

    // ---- Agent lifecycle ----

    /**
     * 预热：提前构建 {@link HarnessAgent}（工作区目录、memory 中间件、技能扫描等），
     * 避免首次分析承担这部分一次性初始化。失败只记日志，后续仍会按需重新构建。
     */
    public void warmup() {
        if (closed) return;
        try {
            getOrCreateHarnessAgent();
        } catch (Exception e) {
            DebugContext.log("AgentScopeAgentRuntime", "warmup_failed",
                    Map.of("error", String.valueOf(e.getMessage())));
        }
    }

    /**
     * 向正在运行的 agent 插入一条人类消息（Claude Code 风格的“运行中插话”）。
     *
     * <p>两段式实现（AgentScope 2.0.4 实测语义）：
     * <ol>
     *   <li>调用 {@code interrupt(userId, sessionId, msg)} —— 会话槽位 key 是
     *       {@code slotKey(userId, sessionId)}，不带上下文的 {@code interrupt(Msg)} 会落到
     *       {@code (__anon__, defaultSessionId)}，与本运行时完全不匹配，插话会被静默丢弃；</li>
     *   <li>本轮以 INTERRUPTED 收尾（“I noticed that you have interrupted me”），但消息文本
     *       *不会*被写入会话状态——因此同时把文本放入 {@link #pendingInterjections}，
     *       chat 循环在收尾后把它作为下一轮输入送入，模型才能真正读到。</li>
     * </ol>
     *
     * @return true 表示消息已入队且 interrupt 已触发（当前确实有运行中的会话）
     */
    public boolean interject(String text) {
        HarnessAgent agent = harnessAgent;
        if (agent == null || text == null || text.isBlank()) {
            return false;
        }
        String sessionId = currentInterjectSessionId;
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        String trimmed = text.trim();
        pendingInterjections.add(trimmed);
        try {
            Msg msg = Msg.builder()
                    .name("user")
                    .role(MsgRole.USER)
                    .textContent(trimmed)
                    .build();
            String userId = System.getProperty("user.name", "burp-user");
            agent.interrupt(userId, sessionId, msg);
            return true;
        } catch (Exception e) {
            // interrupt 失败不会产生 INTERRUPTED 事件来消费队列，回滚避免污染下一轮
            pendingInterjections.remove(trimmed);
            DebugContext.log("AgentScopeAgentRuntime", "interject_failed",
                    Map.of("error", String.valueOf(e.getMessage())));
            return false;
        }
    }

    private HarnessAgent getOrCreateHarnessAgent() {
        HarnessAgent existing = harnessAgent;
        if (existing != null) return existing;
        synchronized (agentBuildLock) {
            if (closed) {
                throw new IllegalStateException("AgentScopeAgentRuntime 已关闭");
            }
            {
                if (harnessAgent == null) {
                    var builder = HarnessAgent.builder()
                            .name(agentName)
                            .model(model);
                    // 工具调用调度守卫：执行前修复模型的近义调用（工具名别名 / 参数名偏差 /
                    // Windows 上的 bash 语法 / headers 字符串），避免一次失败→重试浪费上下文。
                    builder.middleware(new ToolCallGuardMiddleware(msg -> {
                        AppLogBuffer.info("ToolCallGuard", msg);
                        DebugContext.log("ToolCallGuard", "repaired", Map.of("detail", msg));
                    }));
                    if (systemPrompt != null && !systemPrompt.isEmpty()) {
                        builder.sysPrompt(systemPrompt);
                    }
                    Path harnessWorkspace = stateWorkspacePath != null ? stateWorkspacePath : workspacePath;
                    if (harnessWorkspace != null) {
                        builder.workspace(harnessWorkspace);
                    }
                    // .project() 对齐：shell 默认 cwd 指向文件工具实际根（workspace 下的 user.name 子目录），
                    // 而非 LocalFilesystemSpec 默认的 user.dir（Burp 安装目录）。
                    // 该 spec 与 Harness 内部无 spec 时的兜底路径完全一致（resolveFilesystem:
                    // new LocalFilesystemSpec() → toFilesystem），仅 project 字段不同。
                    Path fileToolRoot = resolveFileToolRoot(workspacePath);
                    try {
                        // resolveExecuteCwd 直接返回 shellCwd 不建目录；「新会话」purge 会删掉
                        // <workspace>\<user>，必须在 agent 构建时重建，否则 ProcessBuilder 启动失败
                        Files.createDirectories(fileToolRoot);
                    } catch (Exception e) {
                        DebugContext.log("AgentScopeAgentRuntime", "file_root_mkdir_failed",
                                Map.of("path", fileToolRoot.toString(), "error", String.valueOf(e.getMessage())));
                    }
                    // 沙箱开关：关闭（默认）时文件工具可读写任意路径；
                    // 开启时限制在工作区 / project 根内。该开关只管路径，与权限模式（BYPASS）无关。
                    //
                    // inheritEnv(true) + 显式 PATH：Harness 默认 inheritEnv=false，
                    // 子进程会沿用 Burp 自身的进程环境；部分 Burp 启动方式（快捷方式/启动器/服务）
                    // 把 PATH 裁到只剩自带 JRE 的 bin，导致 python/py/where/curl 全部找不到，
                    // 表现为「脚本写好了却执行不了」。这里显式补全 PATH 并要求继承其余环境变量。
                    java.util.Map<String, String> shellEnv = com.ai.analyzer.tools.ShellEnvironment.augmentedEnv();
                    builder.filesystem(new io.agentscope.harness.agent.filesystem.spec.LocalFilesystemSpec()
                            .project(fileToolRoot)
                            .mode(sandboxEnabled
                                    ? io.agentscope.harness.agent.workspace.LocalFsMode.ROOTED
                                    : io.agentscope.harness.agent.workspace.LocalFsMode.UNRESTRICTED)
                            .inheritEnv(true)
                            .env("PATH", shellEnv.get("PATH")));
                    if (toolkit != null) {
                        builder.toolkit(toolkit);
                    }
                    // 配置上下文压缩（防止 token 超限）
                    var compactionCfg = CompactionConfig.builder()
                            .triggerMessages(30)
                            .keepMessages(10)
                            .truncateArgs(CompactionConfig.TruncateArgsConfig.builder()
                                    .maxArgLength(2000)
                                    .truncationText("... [truncated] ...")
                                    .build());
                    if (maxContextTokens > 0) {
                        // 按 token 预算的 70% 触发压缩，保留 30%
                        int triggerTokens = (int) (maxContextTokens * 0.7);
                        int keepTokens = (int) (maxContextTokens * 0.3);
                        compactionCfg.triggerTokens(triggerTokens)
                                .keepTokens(keepTokens);
                    }
                    if (compactionSummaryPrompt != null) {
                        compactionCfg.summaryPrompt(compactionSummaryPrompt);
                    }
                    builder.compaction(compactionCfg.build());
                    // 配置长期记忆（跨会话持久化）
                    builder.memory(MemoryConfig.defaults());
                    if (disableMemoryTools) {
                        builder.disableMemoryTools();
                    }
                    if (disableMemoryHooks) {
                        builder.disableMemoryHooks();
                    }
                    // 权限模式固定为 BYPASS（最大权限）：敏感工具（extension_info 等）直接执行，
                    // 不进入 ASKING 等待人工确认。历史上 BYPASS 曾被写死以根除 ASKING 暂停卡死，
                    // 故不提供 UI 切换。
                    // 注：这与文件沙箱（LocalFsMode）无关——沙箱管路径，权限模式管工具是否放行。
                    builder.permissionContext(io.agentscope.core.permission.PermissionContextState.builder()
                            .mode(io.agentscope.core.permission.PermissionMode.BYPASS)
                            .build());
                    // 禁用会话持久化：每次请求都是新 sessionId，不残留上一轮的挂起确认状态，
                    // 避免 "Agent is paused for human-in-the-loop confirmation" 跨请求复现
                    builder.disableSessionPersistence();
                    // 启用挂起工具恢复：模型返回一批并发的工具调用时，若部分结果因超时/异常
                    // 未收集到，允许 agent 自动跳过挂起工具而非直接崩溃报错
                    // "Pending tool calls exist without results"
                    builder.enablePendingToolRecovery(true);
                    // 异步工具调用超时：防止单个工具挂死导致整个 Agent 阻塞
                    builder.asyncToolTimeout(java.time.Duration.ofMinutes(3));
                    // 单工具执行超时，避免 MCP 或外部工具长时间无响应
                    builder.toolExecutionConfig(io.agentscope.core.model.ExecutionConfig.builder()
                            .timeout(java.time.Duration.ofSeconds(120))
                            // 1 次：超时后重试会把有副作用的工具（发包/写文件/执行命令）再跑一遍（实测双跑）
                            .maxAttempts(1)
                            .build());
                    // ReAct 循环单轮上限：不设置会用 AgentScope 默认的 10，
                    // 用满后 AgentScope 注入「停下来做总结」的指令，模型就半途收尾。
                    builder.maxIters(Math.max(MIN_MAX_ITERS, maxIters));
                    // 配置大工具结果驱逐（pentest 场景常见）
                    builder.toolResultEviction(
                            io.agentscope.harness.agent.memory.compaction.ToolResultEvictionConfig.builder()
                                    .maxResultChars(16_000)
                                    .build());
                    // 原生子代理能力（agent_spawn/agent_send/agent_list + task_*）默认启用，
                    // 子代理自动继承主代理的模型与工具
                    // 原生开关：按插件配置映射 Harness 内置工具
                    if (disableFilesystemTools) {
                        builder.disableFilesystemTools();
                    }
                    if (disableShellTool) {
                        builder.disableShellTool();
                    }
                    if (enablePlanMode) {
                        builder.enablePlanMode();
                    }
                    if (enableTaskList) {
                        // 任务清单：plan 阶段写的 todos 会在每次推理前以提示形式展示
                        builder.enableTaskList();
                    }
                    if (maxContextTokens > 0) {
                        builder.maxContextTokens(maxContextTokens);
                    }
                    if (skillRepositories != null && !skillRepositories.isEmpty()) {
                        builder.skillRepositories(skillRepositories);
                    }
                    if (stateStoreDir != null) {
                        // 非默认项目：会话状态落在项目目录，项目之间、项目与旧默认位置互不可见
                        builder.stateStore(new io.agentscope.core.state.JsonFileAgentStateStore(stateStoreDir));
                    }
                    HarnessAgent built = builder.build();
                    if (closed) {
                        // 构建期间被 shutdown：不发布（否则成为无人关闭的僵尸 agent）
                        try {
                            built.close();
                        } catch (Exception ignored) {
                        }
                        throw new IllegalStateException("AgentScopeAgentRuntime 已关闭");
                    }
                    harnessAgent = built;
                }
            }
            return harnessAgent;
        }
    }

    // ---- Message conversion ----

    static List<Msg> toAgentScopeMessages(List<com.ai.analyzer.agent.runtime.ChatMessage> messages) {
        List<Msg> result = new ArrayList<>(messages.size());
        for (com.ai.analyzer.agent.runtime.ChatMessage msg : messages) {
            result.add(switch (msg.role()) {
                case SYSTEM -> new SystemMessage(msg.content());
                case USER -> new UserMessage(msg.content());
                case ASSISTANT -> new AssistantMessage(msg.content());
                case TOOL_RESULT -> new ToolResultMessage(
                        null, null, msg.content());
            });
        }
        return result;
    }

    // ---- StreamSession ----

    private static final class AgentScopeStreamSession implements StreamSession {
        private final CompletableFuture<String> future;
        private final Runnable canceller;
        private volatile boolean cancelled;
        private final java.time.Duration timeout;

        AgentScopeStreamSession(CompletableFuture<String> future, Runnable canceller,
                java.time.Duration timeout) {
            this.future = future;
            this.canceller = canceller;
            this.timeout = timeout;
        }

        @Override
        public void cancel() {
            if (cancelled) return;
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
            } catch (java.util.concurrent.ExecutionException e) {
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

    // ---- Builder ----

    public enum Mode { ACTIVE, PASSIVE }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private Mode mode = Mode.ACTIVE;
        private Model model;
        private String systemPrompt;
        private Path workspacePath;
        private Toolkit toolkit;
        /**
         * 单次 agent 运行的整体墙钟预算，&lt;= 0 表示不限时。
         *
         * <p>曾默认 10 分钟，且全代码库无人调用 {@code chatTimeoutMs(...)} 覆盖它，
         * 于是每次分析都被硬卡在 10 分钟：真实渗透里读快照、跑脚本就足以超，
         * 流会以「Timeout on blocking read for 600000000000 NANOSECONDS」整条断开。
         * 不限时仍然可以随时中断（前端 停止 会取消 SwingWorker，
         * 取消信号经 future 传播到 blockLast）。
         */
        private long chatTimeoutMs = 0;
        private boolean disableFilesystemTools;
        private boolean disableShellTool;
        private boolean enablePlanMode;
        private boolean enableTaskList;
        private int maxContextTokens;
        private int maxIters = AgentScopeAgentRuntime.DEFAULT_MAX_ITERS;

        /**
         * ReAct 循环单轮上限（必须 &gt; 0）。
         *
         * <p>AgentScope 默认仅 10 轮。用满后 AgentScope 会向模型注入
         * 「You have failed to generate response within the maximum iterations.
         * Now respond directly by summarizing the current situation.」，
         * 模型于是停下来做总结——渗透测试里表现为「半途停下问要不要继续」。
         * 注意：传 0 并非无限循环，ReActAgent 会抛
         * {@code IllegalArgumentException: maxIters must be &gt; 0}。
         */
        public Builder maxIters(int maxIters) {
            this.maxIters = maxIters;
            return this;
        }
        private boolean sandboxEnabled;
        private List<io.agentscope.core.skill.repository.AgentSkillRepository> skillRepositories;
        /** Harness 内部 agent 名：同时决定状态键与 workspace/agents/<name> 目录，必须按角色唯一 */
        private String agentName = "burp-ai-analyzer";
        /** Harness 自身的 workspace（memory/session/agents 状态）；文件工具仍用 {@link #workspacePath} */
        private Path stateWorkspacePath;
        private boolean disableMemoryTools;
        private boolean disableMemoryHooks;
        private String compactionSummaryPrompt;
        private Path stateStoreDir;
        private int streamMaxRetries = AgentScopeAgentRuntime.DEFAULT_STREAM_MAX_RETRIES;
        private long streamRetryBaseBackoffMs = AgentScopeAgentRuntime.DEFAULT_STREAM_RETRY_BASE_BACKOFF_MS;
        private long streamRetryMaxBackoffMs = AgentScopeAgentRuntime.DEFAULT_STREAM_RETRY_MAX_BACKOFF_MS;

        /** 流式中途失败（已输出部分内容）的自动重试次数上限；0 关闭自动重试。 */
        public Builder streamMaxRetries(int streamMaxRetries) {
            this.streamMaxRetries = Math.max(0, streamMaxRetries);
            return this;
        }

        /** 流式重试退避：baseMs 起步指数翻倍，上限 maxMs（测试可设为 0 立即重试）。 */
        public Builder streamRetryBackoffMs(long baseMs, long maxMs) {
            this.streamRetryBaseBackoffMs = Math.max(0, baseMs);
            this.streamRetryMaxBackoffMs = Math.max(0, maxMs);
            return this;
        }

        /**
         * AgentScope 会话状态库目录（{@code JsonFileAgentStateStore} 根）。null = Harness 默认位置。
         * 非默认项目传 {@code <项目>/.agent-state/<agentName>}，使各项目的模型上下文互相隔离。
         */
        public Builder stateStoreDir(Path stateStoreDir) {
            this.stateStoreDir = stateStoreDir;
            return this;
        }

        /**
         * 是否启用文件沙箱。关闭时文件工具可读写任意路径（{@code LocalFsMode.UNRESTRICTED}），
         * 开启时限制在工作区与 project 根内（{@code LocalFsMode.ROOTED}）。
         * 不设时默认关闭沙箱。
         */
        public Builder sandboxEnabled(boolean sandboxEnabled) {
            this.sandboxEnabled = sandboxEnabled;
            return this;
        }

        /** Active 和 Passive 模式均使用 HarnessAgent（持久会话 + workspace + skills） */
        public Builder mode(Mode mode) {
            this.mode = mode;
            return this;
        }

        /** AgentScope Model 实例（通过 ModelRegistry 或直接构造） */
        public Builder model(Model model) {
            this.model = model;
            return this;
        }

        /** 通过字符串协议创建模型，如 "dashscope:qwen-max" */
        public Builder model(String modelProtocol) {
            this.model = ModelRegistry.resolve(modelProtocol);
            return this;
        }

        public Builder systemPrompt(String systemPrompt) {
            this.systemPrompt = systemPrompt;
            return this;
        }

        /** AgentScope workspace 目录（含 AGENTS.md, MEMORY.md, skills 等） */
        public Builder workspacePath(Path workspacePath) {
            this.workspacePath = workspacePath;
            return this;
        }

        /** AgentScope Toolkit（包含 MCP 客户端、工具等） */
        public Builder toolkit(Toolkit toolkit) {
            this.toolkit = toolkit;
            return this;
        }

        public Builder chatTimeoutMs(long chatTimeoutMs) {
            this.chatTimeoutMs = chatTimeoutMs;
            return this;
        }

        /** 解析为 blockLast 用的超时；&lt;= 0 时返回 null 表示不限时 */
        private java.time.Duration timeout() {
            return chatTimeoutMs > 0
                    ? java.time.Duration.ofMillis(chatTimeoutMs)
                    : null;
        }

        /** 禁用 Harness 原生文件系统工具（read_file/write_file/edit_file/grep/glob），默认开启 */
        public Builder disableFilesystemTools() {
            this.disableFilesystemTools = true;
            return this;
        }

        /** 禁用 Harness 原生 Shell 工具（注册名 execute），默认开启 */
        public Builder disableShellTool() {
            this.disableShellTool = true;
            return this;
        }

        /** 启用 Harness Plan Mode（PlanEnterTool/PlanWriteTool/PlanExitTool），默认关闭 */
        public Builder enablePlanMode(boolean enablePlanMode) {
            this.enablePlanMode = enablePlanMode;
            return this;
        }

        /** 启用 Harness 任务清单（todo_write + 每轮推理前展示 todos），默认关闭 */
        public Builder enableTaskList(boolean enableTaskList) {
            this.enableTaskList = enableTaskList;
            return this;
        }

        /** 上下文 token 预算上限，<=0 表示使用 Harness 默认值 */
        public Builder maxContextTokens(int maxContextTokens) {
            this.maxContextTokens = maxContextTokens;
            return this;
        }

        /** 注入外部技能仓库（如 FileSystemSkillRepository），Harness 会自动将技能提示注入上下文 */
        public Builder skillRepositories(List<io.agentscope.core.skill.repository.AgentSkillRepository> skillRepositories) {
            this.skillRepositories = skillRepositories;
            return this;
        }

        /** 按角色唯一的 Harness agent 名（active / sidebar / organizer），避免状态键冲突 */
        public Builder agentName(String agentName) {
            if (agentName != null && !agentName.isBlank()) {
                this.agentName = agentName.trim();
            }
            return this;
        }

        /**
         * Harness 自身的状态/记忆 workspace。不设时与文件工具 workspace 相同。
         * 多个 agent 并存时必须分开，否则 MEMORY.md 与 session 状态会并发写同一目录。
         */
        public Builder stateWorkspacePath(Path stateWorkspacePath) {
            this.stateWorkspacePath = stateWorkspacePath;
            return this;
        }

        /** 禁用长期记忆工具（memory_save/search/get）；主动/整理 agent 使用 */
        public Builder disableMemoryTools() {
            this.disableMemoryTools = true;
            return this;
        }

        /** 自定义压缩摘要提示词（需含 {messages}）；整理 agent 用它在压缩时保留循环状态 */
        public Builder compactionSummaryPrompt(String prompt) {
            this.compactionSummaryPrompt = prompt != null && prompt.contains("{messages}") ? prompt : null;
            return this;
        }

        /** 禁用记忆刷写/整合钩子，避免与侧栏 agent 并发写 MEMORY.md */
        public Builder disableMemoryHooks() {
            this.disableMemoryHooks = true;
            return this;
        }

        public AgentScopeAgentRuntime build() {
            if (model == null) {
                throw new IllegalStateException("model is required");
            }
            return new AgentScopeAgentRuntime(this);
        }
    }
}
