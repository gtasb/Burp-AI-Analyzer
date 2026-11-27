package com.ai.analyzer.agent.runtime;

import com.ai.analyzer.core.AgentConfig.ApiProvider;
import com.ai.analyzer.core.AgentScopeModelFactory;
import com.ai.analyzer.testutil.FakeLlmServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 致命缺陷回归：取消/shutdown 后 blockLast 永久挂死（只 cancel 上游不产生终止信号）。
 */
@DisplayName("运行时取消/关闭不挂死")
class RuntimeCancelNoHangTest {

    @TempDir
    Path tmp;
    FakeLlmServer server;

    @BeforeEach
    void setUp() throws Exception {
        server = new FakeLlmServer();
        server.hangMarker = "HANG-ME";
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    io.agentscope.core.model.Model model() {
        return AgentScopeModelFactory.create(ApiProvider.OPENAI_COMPATIBLE, "sk-test",
                server.baseUrl(), "deepseek-flash", false, "");
    }

    AgentScopeAgentRuntime harness(String name) {
        return AgentScopeAgentRuntime.builder().model(model()).toolkit(new io.agentscope.core.tool.Toolkit())
                .agentName(name).workspacePath(tmp).stateWorkspacePath(tmp.resolve(".agents").resolve(name))
                .disableMemoryTools().disableMemoryHooks().systemPrompt("t").maxIters(4).build();
    }

    static final RuntimeEventListener NOOP = new RuntimeEventListener() {
        @Override
        public void onEvent(RuntimeEvent event) {
        }
    };

    Thread chatAsync(AgentRuntime rt, String sid, RuntimeEventListener l, AtomicReference<Throwable> err) {
        Thread t = new Thread(() -> {
            try {
                rt.chat("HANG-ME " + sid, sid, l);
            } catch (Throwable e) {
                if (err != null) err.set(e);
            }
        }, "chat-" + sid);
        t.setDaemon(true);
        t.start();
        return t;
    }

    @Test
    @DisplayName("HarnessAgent: cancelCurrent 后 chat 及时返回，锁释放，下一轮可用")
    void harnessCancelReturns() throws Exception {
        AgentScopeAgentRuntime rt = harness("burp-ai-cancel");
        try {
            Thread t = chatAsync(rt, "s1", NOOP, null);
            assertThat(server.awaitHanging(30_000)).isTrue();
            long t0 = System.currentTimeMillis();
            assertThat(rt.cancelCurrent()).isTrue();
            t.join(3_000);
            assertThat(t.isAlive()).as("取消后 chat 必须返回（旧实现永久挂死）").isFalse();
            assertThat(System.currentTimeMillis() - t0).isLessThan(3_000);
            assertThat(rt.isChatActive()).isFalse();

            server.hangMarker = null;
            Thread t2 = new Thread(() -> rt.chat("next", "s2", NOOP));
            t2.setDaemon(true);
            t2.start();
            t2.join(15_000);
            assertThat(t2.isAlive()).as("chatLock 已释放").isFalse();
            assertThat(server.lastBody()).contains("next");
        } finally {
            server.release();
            rt.shutdown();
        }
    }

    @Test
    @DisplayName("HarnessAgent: shutdown 让在途 chat 返回；之后 chat 抛异常、warmup 不复活 agent")
    void harnessShutdownReturnsAndStaysClosed() throws Exception {
        AgentScopeAgentRuntime rt = harness("burp-ai-shutdown");
        Thread t = chatAsync(rt, "s1", NOOP, null);
        assertThat(server.awaitHanging(30_000)).isTrue();
        long t0 = System.currentTimeMillis();
        rt.shutdown();
        t.join(3_000);
        assertThat(t.isAlive()).isFalse();
        assertThat(System.currentTimeMillis() - t0).isLessThan(3_000);
        server.release();
        assertThat(rt.isClosed()).isTrue();
        rt.warmup();
        assertThatThrownBy(() -> rt.chat("x", "s3", NOOP)).isInstanceOf(IllegalStateException.class);
        assertThat(rt.deleteSessionState("s1")).isFalse();
    }

    ReActAgentRuntime react() {
        return ReActAgentRuntime.builder().model(model()).toolkit(new io.agentscope.core.tool.Toolkit())
                .systemPrompt("t").maxIters(4).build();
    }

    @Test
    @DisplayName("ReAct: cancelAll 让每个在途 chat 1s 内返回并回调 onError(CancellationException)")
    void reactCancelAll() throws Exception {
        ReActAgentRuntime rt = react();
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        RuntimeEventListener l = new RuntimeEventListener() {
            @Override
            public void onEvent(RuntimeEvent event) {
            }

            @Override
            public void onError(Throwable error) {
                errors.add(error);
            }
        };
        Thread t1 = chatAsync(rt, "p1", l, null);
        assertThat(server.awaitHanging(30_000)).isTrue();
        server.expectAnotherHang(); // 第二个请求同样挂起
        Thread t2 = chatAsync(rt, "p2", l, null);
        assertThat(server.awaitHanging(30_000)).isTrue();
        long deadline = System.currentTimeMillis() + 5_000;
        while (rt.activeChatCount() < 2 && System.currentTimeMillis() < deadline) Thread.sleep(20);
        assertThat(rt.activeChatCount()).isEqualTo(2);

        long t0 = System.currentTimeMillis();
        rt.cancelAll();
        t1.join(1_000);
        t2.join(Math.max(1, 1_000 - (System.currentTimeMillis() - t0)));
        assertThat(t1.isAlive()).isFalse();
        assertThat(t2.isAlive()).isFalse();
        assertThat(System.currentTimeMillis() - t0).isLessThan(1_500);
        assertThat(errors).hasSize(2).allMatch(e -> e instanceof java.util.concurrent.CancellationException);
        assertThat(rt.activeChatCount()).isZero();
        server.release();
    }

    @Test
    @DisplayName("ReAct: shutdown 后在途返回，新的 chat 立即抛异常")
    void reactShutdown() throws Exception {
        ReActAgentRuntime rt = react();
        Thread t = chatAsync(rt, "p1", NOOP, null);
        assertThat(server.awaitHanging(30_000)).isTrue();
        rt.shutdown();
        t.join(1_000);
        assertThat(t.isAlive()).isFalse();
        server.release();
        assertThatThrownBy(() -> rt.chat("x", "p9", NOOP)).isInstanceOf(IllegalStateException.class);
    }
}
