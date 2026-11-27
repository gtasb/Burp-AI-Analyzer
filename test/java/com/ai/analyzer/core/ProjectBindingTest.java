package com.ai.analyzer.core;

import com.ai.analyzer.core.AgentConfig.ApiProvider;
import com.ai.analyzer.project.ProjectContext;
import com.ai.analyzer.project.ProjectManager;
import com.ai.analyzer.testutil.FakeLlmServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 会话 / agent 运行时按项目绑定（AgentApiClient.bindProject）。
 * 必须用 -Duser.home=<临时> -Dagentscope.state.home=<临时> 运行（默认项目的 AgentScope 状态走全局位置）。
 */
@DisplayName("AgentApiClient.bindProject - 项目隔离")
class ProjectBindingTest {

    @TempDir
    Path tmp;
    FakeLlmServer server;
    ProjectManager pm;
    ProjectContext a;
    ProjectContext b;
    final List<AgentApiClient> clients = new java.util.ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        server = new FakeLlmServer();
        pm = new ProjectManager(tmp.resolve("ws"), msg -> { });
        String idA = pm.create("项目A", "A 的说明", List.of("a.example")).id();
        String idB = pm.create("项目B", "", List.of()).id();
        a = pm.switchTo(idA);
        b = pm.switchTo(idB);
    }

    @AfterEach
    void tearDown() {
        clients.forEach(AgentApiClient::shutdownForUnload);
        server.close();
        pm.close();
    }

    AgentApiClient client(AgentRole role) {
        AgentApiClient c = new AgentApiClient(null, server.baseUrl(), "sk-test", role);
        c.setApiProvider(ApiProvider.OPENAI_COMPATIBLE);
        c.setModel("deepseek-flash");
        c.setEnableMcp(false);
        c.setEnableRagMcp(false);
        c.setEnableChromeMcp(false);
        c.setEnableSearch(false);
        c.setEnableCliTool(false);
        c.setEnableSkills(false);
        clients.add(c);
        return c;
    }

    static void run(AgentApiClient c, String prompt) throws Exception {
        c.analyzeRequestStream("", prompt, chunk -> { });
    }

    @Test
    @DisplayName("A 的消息不出现在 B 的模型请求里；切回 A 能续聊；系统提示词带项目范围")
    void isolatedAndResumable() throws Exception {
        AgentApiClient c = client(AgentRole.ACTIVE);
        c.bindProject(a);
        String sidA = c.getCurrentSessionId();
        run(c, "SECRET-A-1");
        assertThat(server.lastBody()).contains("项目A").contains("a.example").contains("范围外的主机一律禁止");

        c.bindProject(b);
        assertThat(c.getCurrentSessionId()).isNotEqualTo(sidA);
        run(c, "hello-B");
        assertThat(server.lastBody()).contains("hello-B").doesNotContain("SECRET-A-1").contains("项目B");

        c.bindProject(a);
        assertThat(c.getCurrentSessionId()).as("恢复 A 上次的会话 id").isEqualTo(sidA);
        run(c, "again-A");
        assertThat(server.lastBody()).contains("SECRET-A-1").doesNotContain("hello-B");
        assertThat(a.lastSessionId(AgentRole.ACTIVE)).isEqualTo(sidA);
        // 状态落在项目目录里，不在全局 ~/.agentscope
        assertThat(a.agentStateHome().resolve("burp-ai-active")).exists();
    }

    @Test
    @DisplayName("重启（新 ProjectManager + 新客户端 + 同一状态）后仍能续聊——非默认项目与默认项目")
    void resumesAfterRestart() throws Exception {
        AgentApiClient c1 = client(AgentRole.ACTIVE);
        c1.bindProject(a);
        run(c1, "SECRET-RESTART-A");
        c1.shutdownForUnload();
        ProjectContext def = pm.switchTo("default");
        AgentApiClient d1 = client(AgentRole.ACTIVE);
        d1.bindProject(def);
        run(d1, "SECRET-RESTART-DEFAULT");
        d1.shutdownForUnload();
        String idA = a.id();
        pm.close();

        pm = new ProjectManager(tmp.resolve("ws"), msg -> { });
        AgentApiClient c2 = client(AgentRole.ACTIVE);
        c2.bindProject(pm.switchTo(idA));
        run(c2, "after-restart");
        assertThat(server.lastBody()).contains("SECRET-RESTART-A").doesNotContain("SECRET-RESTART-DEFAULT");

        AgentApiClient d2 = client(AgentRole.ACTIVE);
        d2.bindProject(pm.switchTo("default"));
        run(d2, "after-restart-default");
        assertThat(server.lastBody()).contains("SECRET-RESTART-DEFAULT").doesNotContain("SECRET-RESTART-A");
    }

    @Test
    @DisplayName("切换项目时在途流 3s 内返回，结果不落新项目")
    void switchCancelsInFlight() throws Exception {
        AgentApiClient c = client(AgentRole.ACTIVE);
        c.bindProject(a);
        c.setNextRunContext("GET", "https://a.example/x", true);
        server.hangMarker = "HANG-ME";
        AtomicReference<Throwable> err = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                run(c, "HANG-ME please");
            } catch (Throwable e) {
                err.set(e);
            }
        });
        t.setDaemon(true);
        t.start();
        assertThat(server.awaitHanging(30_000)).isTrue();
        long t0 = System.currentTimeMillis();
        c.bindProject(b);
        t.join(3_000);
        assertThat(t.isAlive()).as("bindProject 后在途流必须及时返回").isFalse();
        assertThat(System.currentTimeMillis() - t0).isLessThan(3_000);
        assertThat(c.isAnalysisInFlight()).isFalse();
        assertThat(c.getLastCompletedRun()).as("取消的轮次不产生交接").isNull();
        assertThat(b.sessions().list()).isEmpty();
        server.release();

        // 通道没有被挂死：B 上的下一轮正常
        server.hangMarker = null;
        run(c, "next-in-B");
        assertThat(server.lastBody()).contains("next-in-B").doesNotContain("HANG-ME");
        assertThat(c.getLastCompletedRun().project()).isSameAs(b);
        assertThat(c.getLastCompletedRun().sessionId()).isEqualTo(c.getCurrentSessionId());
    }

    @Test
    @DisplayName("侧栏摘要只进同一项目的主动 agent")
    void digestsPerProject() throws Exception {
        AgentApiClient side = client(AgentRole.SIDEBAR);
        side.bindProject(a);
        server.replyText = "SIDEBAR-CONCLUSION-A";
        run(side, "q");
        assertThat(a.digests().renderForPrompt(1000)).contains("SIDEBAR-CONCLUSION-A");
        assertThat(b.digests().size()).isZero();

        server.replyText = "ack";
        AgentApiClient active = client(AgentRole.ACTIVE);
        active.bindProject(b);
        run(active, "in-b");
        assertThat(server.lastBody()).doesNotContain("SIDEBAR-CONCLUSION-A");
        active.bindProject(a);
        run(active, "in-a");
        assertThat(server.lastBody()).contains("SIDEBAR-CONCLUSION-A");
    }

    @Test
    @DisplayName("首轮→第二轮同 sid；＋会话不删旧会话状态；删除会话只删该 sid 的状态")
    void sessionsLifecycle() throws Exception {
        AgentApiClient c = client(AgentRole.ACTIVE);
        c.bindProject(a);
        String sid1 = c.ensureTrackedSession("t1");
        run(c, "S1-SECRET");
        assertThat(c.getCurrentSessionId()).isEqualTo(sid1);
        run(c, "S1-second");
        assertThat(server.lastBody()).contains("S1-SECRET");

        String sid2 = c.beginTrackedSession("t2");
        assertThat(sid2).isNotEqualTo(sid1);
        run(c, "S2-SECRET");
        assertThat(server.lastBody()).doesNotContain("S1-SECRET");

        assertThat(c.switchSession(sid1)).isTrue();
        run(c, "back-to-1");
        assertThat(server.lastBody()).as("＋会话后旧会话上下文仍在").contains("S1-SECRET").doesNotContain("S2-SECRET");

        c.startNewSession();
        assertThat(c.deleteSessionState(sid1)).isTrue();
        assertThat(c.switchSession(sid1)).isTrue();
        run(c, "after-delete");
        assertThat(server.lastBody()).doesNotContain("S1-SECRET");
        assertThat(c.switchSession(sid2)).isTrue();
        run(c, "s2-again");
        assertThat(server.lastBody()).as("删除 sid1 不影响 sid2").contains("S2-SECRET");
    }

    @Test
    @DisplayName("项目说明里的模板占位符原样进入系统提示词（sysPrompt 不做模板解析，无需转义）")
    void promptNotTemplated() throws Exception {
        ProjectContext t = pm.switchTo(pm.create("模板项目", "说明 {{agent_name}} ${user.home} {workspace} %s", List.of()).id());
        AgentApiClient c = client(AgentRole.ACTIVE);
        c.bindProject(t);
        run(c, "x");
        assertThat(server.lastBody()).contains("{{agent_name}} ${user.home} {workspace} %s");
    }

    @Test
    @DisplayName("EDT 捕获的 epoch/sid 与执行时不一致：放弃本轮，不跨项目发送")
    void staleEpochRejected() throws Exception {
        AgentApiClient c = client(AgentRole.ACTIVE);
        c.bindProject(a);
        long epochA = c.projectEpoch();
        String sidA = c.getCurrentSessionId();
        c.bindProject(b); // UI 捕获之后、工作线程执行之前切了项目
        int before = server.bodies.size();
        assertThat(c.analyzeRequestStream("", "STALE-RUN", chunk -> { }, epochA, sidA)).isFalse();
        assertThat(server.bodies.size()).isEqualTo(before);
        assertThat(c.getLastCompletedRun()).isNull();
        // 一致时正常
        assertThat(c.analyzeRequestStream("", "FRESH-RUN", chunk -> { }, c.projectEpoch(), c.getCurrentSessionId())).isTrue();
        assertThat(c.getLastCompletedRun().project()).isSameAs(b);
    }

    @Test
    @DisplayName("未绑定项目时可用：不 NPE、不注册图谱工具")
    void unboundWorks() throws Exception {
        AgentApiClient c = client(AgentRole.ACTIVE);
        assertThat(c.project()).isNull();
        run(c, "unbound-hello");
        assertThat(server.lastBody()).contains("unbound-hello").doesNotContain("graph_overview\"");
        assertThat(c.getLastCompletedRun().project()).isNull();
        c.bindProject(null);
        run(c, "unbound-2");
    }
}
