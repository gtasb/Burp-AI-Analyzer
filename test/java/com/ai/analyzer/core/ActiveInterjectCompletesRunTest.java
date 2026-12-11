package com.ai.analyzer.core;

import com.ai.analyzer.core.AgentConfig.ApiProvider;
import com.ai.analyzer.testutil.FakeLlmServer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 插话后本轮仍必须算“已完成”并写出交接（Loop 自动继续的前提）。
 *
 * <p>真实缺陷（2026-12-01 日志）：插话让本轮以 INTERRUPTED 收尾，运行时补投后正常跑完，
 * 但客户端的“已中断”标记是粘滞的 → completed=false → 不写 lastCompletedRun →
 * organizer 永不触发 → Loop 永远不自动继续。运行时的 RESUMED 事件负责清除该标记。
 */
@DisplayName("AgentApiClient - 插话恢复后本轮仍算完成")
class ActiveInterjectCompletesRunTest {

    @Test
    @DisplayName("interject during run: resumed run completes and produces lastCompletedRun")
    void interjectedRunCompletes() throws Exception {
        FakeLlmServer server = new FakeLlmServer();
        AgentApiClient client = new AgentApiClient(null, server.baseUrl(), "sk-test", AgentRole.ACTIVE);
        client.setApiProvider(ApiProvider.OPENAI_COMPATIBLE);
        client.setModel("deepseek-flash");
        client.setEnableMcp(false);
        client.setEnableRagMcp(false);
        client.setEnableChromeMcp(false);
        client.setEnableSearch(false);
        client.setEnableCliTool(false);
        client.setEnableSkills(false);
        try {
            server.hangMarker = "HANG-ACTIVE";
            AtomicBoolean completed = new AtomicBoolean(false);
            AtomicReference<Throwable> error = new AtomicReference<>();
            Thread runner = new Thread(() -> {
                try {
                    completed.set(client.analyzeRequestStream("", "HANG-ACTIVE please", chunk -> { }, -1, null));
                } catch (Throwable e) {
                    error.set(e);
                }
            });
            runner.setDaemon(true);
            runner.start();

            assertThat(server.awaitHanging(30_000)).as("首个模型请求必须已发出").isTrue();
            assertThat(client.interject("NOTE-FROM-HUMAN: stop and answer")).isTrue();
            // 放行假模型服务，避免补投轮再次挂 60s
            server.release();

            runner.join(30_000);
            assertThat(runner.isAlive()).as("插话后本轮必须正常收尾").isFalse();
            assertThat(error.get()).isNull();

            assertThat(completed.get())
                    .as("插话恢复并正常完成后必须算“已完成”，否则 Loop 永不自动继续")
                    .isTrue();
            assertThat(client.getLastCompletedRun())
                    .as("算完成才写交接（organizer/Loop 的唯一触发源）")
                    .isNotNull();
            assertThat(server.bodies.get(server.bodies.size() - 1))
                    .as("插话文本必须作为补投轮输入进入模型请求")
                    .contains("NOTE-FROM-HUMAN");
        } finally {
            server.release();
            client.shutdownForUnload();
            server.close();
        }
    }
}
