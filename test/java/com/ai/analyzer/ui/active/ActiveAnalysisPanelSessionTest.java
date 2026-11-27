package com.ai.analyzer.ui.active;

import burp.api.montoya.MontoyaApi;
import burp.api.montoya.logging.Logging;
import com.ai.analyzer.core.AgentApiClient;
import com.ai.analyzer.core.AgentConfig.ApiProvider;
import com.ai.analyzer.core.AgentRole;
import com.ai.analyzer.core.SessionStore;
import com.ai.analyzer.project.ProjectContext;
import com.ai.analyzer.project.ProjectManager;
import com.ai.analyzer.testutil.FakeLlmServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import javax.swing.JComboBox;
import javax.swing.SwingUtilities;
import java.lang.reflect.Field;
import java.nio.file.Path;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;

/** 主动面板的会话按项目绑定：首轮上下文、＋会话、删除、切项目、重启恢复。 */
@DisplayName("ActiveAnalysisPanel - 会话与项目")
class ActiveAnalysisPanelSessionTest {

    @TempDir
    Path tmp;
    FakeLlmServer server;
    ProjectManager pm;
    ProjectContext a;
    ProjectContext b;
    MontoyaApi api;
    final List<AgentApiClient> clients = new java.util.ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        server = new FakeLlmServer();
        pm = new ProjectManager(tmp.resolve("ws"), m -> { });
        a = pm.switchTo(pm.create("A", "", List.of()).id());
        b = pm.switchTo(pm.create("B", "", List.of()).id());
        api = Mockito.mock(MontoyaApi.class);
        Mockito.when(api.logging()).thenReturn(Mockito.mock(Logging.class));
    }

    @AfterEach
    void tearDown() {
        clients.forEach(AgentApiClient::shutdownForUnload);
        server.close();
        pm.close();
    }

    AgentApiClient client(ProjectContext ctx) {
        AgentApiClient c = new AgentApiClient(api, server.baseUrl(), "sk-test", AgentRole.ACTIVE);
        c.setApiProvider(ApiProvider.OPENAI_COMPATIBLE);
        c.setModel("deepseek-flash");
        c.setEnableMcp(false);
        c.setEnableRagMcp(false);
        c.setEnableChromeMcp(false);
        c.setEnableSearch(false);
        c.setEnableCliTool(false);
        c.bindProject(ctx);
        clients.add(c);
        return c;
    }

    ActiveAnalysisPanel panel(AgentApiClient c) throws Exception {
        ActiveAnalysisPanel[] p = new ActiveAnalysisPanel[1];
        SwingUtilities.invokeAndWait(() -> {
            p[0] = new ActiveAnalysisPanel(api);
            p[0].bind(c, null, null, null);
        });
        return p[0];
    }

    static void waitUntil(BooleanSupplier cond, long ms) throws Exception {
        long deadline = System.currentTimeMillis() + ms;
        while (!cond.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) throw new AssertionError("等待超时");
            Thread.sleep(30);
            SwingUtilities.invokeAndWait(() -> { });
        }
    }

    /** 在面板里发一轮并等它完全结束（含异步落盘）。 */
    static void send(ActiveAnalysisPanel p, SessionStore store, String text) throws Exception {
        int before = totalTurns(store);
        SwingUtilities.invokeAndWait(() -> {
            p.getPromptArea().setText(text);
            p.performAnalysis();
        });
        waitUntil(() -> !p.isAnalyzing() && totalTurns(store) > before, 30_000);
    }

    static int totalTurns(SessionStore store) {
        return store.list().stream().mapToInt(SessionStore.Session::turnCount).sum();
    }

    @SuppressWarnings("unchecked")
    static JComboBox<SessionStore.Session> combo(ActiveAnalysisPanel p) throws Exception {
        Field f = ActiveAnalysisPanel.class.getDeclaredField("sessionCombo");
        f.setAccessible(true);
        return (JComboBox<SessionStore.Session>) f.get(p);
    }

    static String selectedId(ActiveAnalysisPanel p) throws Exception {
        Object[] out = new Object[1];
        JComboBox<SessionStore.Session> c = combo(p);
        SwingUtilities.invokeAndWait(() -> out[0] = c.getSelectedItem());
        return out[0] instanceof SessionStore.Session s ? s.id() : null;
    }

    static boolean timelineEmpty(ActiveAnalysisPanel p) throws Exception {
        Field f = ActiveAnalysisPanel.class.getDeclaredField("timeline");
        f.setAccessible(true);
        ChatTimeline t = (ChatTimeline) f.get(p);
        boolean[] out = new boolean[1];
        SwingUtilities.invokeAndWait(() -> out[0] = t.isEmpty());
        return out[0];
    }

    @Test
    @DisplayName("首轮与第二轮用同一会话 id（首轮上下文不丢）")
    void firstTurnContextKept() throws Exception {
        AgentApiClient c = client(a);
        ActiveAnalysisPanel p = panel(c);
        String sid = c.getCurrentSessionId();
        send(p, a.sessions(), "TURN1-SECRET");
        send(p, a.sessions(), "turn2");
        assertThat(server.lastBody()).contains("TURN1-SECRET");
        assertThat(c.getCurrentSessionId()).isEqualTo(sid);
        assertThat(a.sessions().list()).hasSize(1);
        assertThat(a.sessions().detail(sid).turns()).hasSize(2);
        assertThat(selectedId(p)).isEqualTo(sid);
    }

    @Test
    @DisplayName("＋会话只换 id，切回旧会话能续聊；删除会话删记录与上下文")
    void newSessionAndDelete() throws Exception {
        AgentApiClient c = client(a);
        ActiveAnalysisPanel p = panel(c);
        String sid1 = c.getCurrentSessionId();
        send(p, a.sessions(), "S1-SECRET");

        SwingUtilities.invokeAndWait(p::startNewSession);
        String sid2 = c.getCurrentSessionId();
        assertThat(sid2).isNotEqualTo(sid1);
        send(p, a.sessions(), "S2-SECRET");
        assertThat(server.lastBody()).doesNotContain("S1-SECRET");
        assertThat(a.sessions().list()).hasSize(2);

        JComboBox<SessionStore.Session> combo = combo(p);
        SwingUtilities.invokeAndWait(() -> {
            for (int i = 0; i < combo.getItemCount(); i++) {
                if (combo.getItemAt(i).id().equals(sid1)) combo.setSelectedIndex(i);
            }
        });
        assertThat(c.getCurrentSessionId()).isEqualTo(sid1);
        assertThat(timelineEmpty(p)).as("切回时重放轮次").isFalse();
        send(p, a.sessions(), "back-to-1");
        assertThat(server.lastBody()).contains("S1-SECRET").doesNotContain("S2-SECRET");

        SwingUtilities.invokeAndWait(() -> p.deleteSession(sid1));
        assertThat(a.sessions().detail(sid1)).isNull();
        assertThat(c.getCurrentSessionId()).isNotEqualTo(sid1).isNotEqualTo(sid2);
        Path stateDir = a.agentStateHome().resolve("burp-ai-active")
                .resolve(System.getProperty("user.name")).resolve(sid1);
        waitUntil(() -> !java.nio.file.Files.exists(stateDir), 10_000);
        assertThat(a.agentStateHome().resolve("burp-ai-active")
                .resolve(System.getProperty("user.name")).resolve(sid2)).as("其它会话的状态不受影响").exists();
    }

    /** 不连模型的整理客户端：runTurn 等门闩，之后给出预设决策；项目始终跟随主动客户端（模拟协调器层面的检查被绕过）。 */
    static final class LateOrganizer extends AgentApiClient {
        final com.ai.analyzer.agent.organizer.OrganizerTool tool =
                new com.ai.analyzer.agent.organizer.OrganizerTool(null, null);
        final java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch proceed = new java.util.concurrent.CountDownLatch(1);
        final AgentApiClient active;
        volatile boolean continueDecision;
        /** 非空时项目固定（模拟整理客户端还停在旧项目上，协调器层面的检查放行） */
        volatile ProjectContext fixedProject;

        LateOrganizer(AgentApiClient active) {
            super(null, "http://localhost", "k", AgentRole.ORGANIZER);
            this.active = active;
        }

        @Override
        public ProjectContext project() {
            ProjectContext f = fixedProject;
            return f != null ? f : active.project();
        }

        @Override
        public com.ai.analyzer.agent.organizer.OrganizerTool getOrganizerTool() {
            return tool;
        }

        @Override
        public String runTurn(String prompt, java.util.function.Consumer<String> onChunk) {
            entered.countDown();
            try {
                proceed.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            tool.finish(continueDecision, continueDecision ? "LATE-INSTRUCTION" : "", "",
                    continueDecision ? "" : "LATE-REPORT-BODY");
            return "done";
        }
    }

    static String timelineText(ActiveAnalysisPanel p) throws Exception {
        Field f = ActiveAnalysisPanel.class.getDeclaredField("timeline");
        f.setAccessible(true);
        StringBuilder sb = new StringBuilder();
        SwingUtilities.invokeAndWait(() -> collect((java.awt.Container) uncheckedGet(f, p), sb));
        return sb.toString();
    }

    static Object uncheckedGet(Field f, Object o) {
        try {
            return f.get(o);
        } catch (IllegalAccessException e) {
            throw new RuntimeException(e);
        }
    }

    static void collect(java.awt.Container c, StringBuilder sb) {
        for (java.awt.Component ch : c.getComponents()) {
            if (ch instanceof javax.swing.text.JTextComponent t) sb.append(t.getText()).append('\n');
            if (ch instanceof javax.swing.JLabel l) sb.append(l.getText()).append('\n');
            if (ch instanceof java.awt.Container k) collect(k, sb);
        }
    }

    com.ai.analyzer.agent.organizer.OrganizerCoordinator wire(ActiveAnalysisPanel p, LateOrganizer org,
                                                              List<String> continued) {
        com.ai.analyzer.agent.organizer.OrganizerCoordinator[] c = new com.ai.analyzer.agent.organizer.OrganizerCoordinator[1];
        c[0] = new com.ai.analyzer.agent.organizer.OrganizerCoordinator(org,
                instr -> SwingUtilities.invokeLater(() -> {
                    continued.add(instr);
                    p.continueWithInstruction(instr);
                }),
                r -> p.showOrganizerReport(r.markdown(), r.file()),
                p::setOrganizerPhase, p::appendOrganizerEvent, () -> true, () -> 0);
        p.setOnRunCompleted(c[0]::onActiveRunCompleted);
        p.bindAutoContinue(() -> true, v -> { });
        return c[0];
    }

    @Test
    @DisplayName("M3：开跑后切了会话，旧整理轮的报告/阶段/续跑都不进当前界面")
    void lateOrganizerRoundDropped() throws Exception {
        AgentApiClient c = client(a);
        ActiveAnalysisPanel p = panel(c);
        LateOrganizer org = new LateOrganizer(c);
        org.continueDecision = false;
        List<String> continued = new java.util.concurrent.CopyOnWriteArrayList<>();
        var coord = wire(p, org, continued);
        send(p, a.sessions(), "ROUND-1");
        assertThat(org.entered.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        // 整理轮还在跑时用户开了新会话（不经停止路径：没有绑定 stopLoop）
        SwingUtilities.invokeAndWait(p::startNewSession);
        org.proceed.countDown();
        assertThat(coord.awaitIdle(10_000)).isTrue();
        waitUntil(() -> true, 300);
        assertThat(timelineText(p)).doesNotContain("LATE-REPORT-BODY");
        assertThat(timelineText(p)).doesNotContain("已完成：报告已生成");
    }

    @Test
    @DisplayName("M3：切项目后旧整理轮给出的续跑指令被丢弃，不会在新项目里开跑")
    void lateContinuationDropped() throws Exception {
        AgentApiClient c = client(a);
        ActiveAnalysisPanel p = panel(c);
        LateOrganizer org = new LateOrganizer(c);
        org.continueDecision = true;
        org.fixedProject = a;
        List<String> continued = new java.util.concurrent.CopyOnWriteArrayList<>();
        var coord = wire(p, org, continued);
        send(p, a.sessions(), "ROUND-1");
        assertThat(org.entered.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        c.bindProject(b);
        SwingUtilities.invokeAndWait(p::resetForProject);
        int before = server.bodies.size();
        org.proceed.countDown();
        assertThat(coord.awaitIdle(10_000)).isTrue();
        waitUntil(() -> !continued.isEmpty(), 5_000);
        Thread.sleep(500);
        waitUntil(() -> !p.isAnalyzing(), 5_000);
        assertThat(server.bodies.size()).as("旧轮的续跑不得在新项目发请求").isEqualTo(before);
        assertThat(b.sessions().list()).isEmpty();
    }

    @Test
    @DisplayName("resetForProject 在整理链运行时走停止路径（不只是隐藏按钮）")
    void resetStopsOrganizerChain() throws Exception {
        AgentApiClient c = client(a);
        ActiveAnalysisPanel p = panel(c);
        java.util.concurrent.atomic.AtomicInteger stops = new java.util.concurrent.atomic.AtomicInteger();
        p.bindStopLoop(stops::incrementAndGet);
        p.setOrganizerPhase("整理中（第 1 轮）");
        waitUntil(() -> true, 200);
        c.bindProject(b);
        SwingUtilities.invokeAndWait(p::resetForProject);
        assertThat(stops.get()).isEqualTo(1);
    }

    @Test
    @DisplayName("M2：purgeAgentMemory 换了 id 后 syncSessionFromClient 让面板对齐")
    void syncAfterPurge() throws Exception {
        AgentApiClient c = client(a);
        ActiveAnalysisPanel p = panel(c);
        String old = c.getCurrentSessionId();
        send(p, a.sessions(), "BEFORE-PURGE");
        c.purgeAgentMemory();
        String fresh = c.getCurrentSessionId();
        assertThat(fresh).isNotEqualTo(old);
        SwingUtilities.invokeAndWait(p::syncSessionFromClient);
        assertThat(selectedId(p)).isNull();
        assertThat(timelineEmpty(p)).isTrue();
        send(p, a.sessions(), "AFTER-PURGE");
        assertThat(a.sessions().detail(fresh)).isNotNull();
        assertThat(a.sessions().detail(fresh).turns()).hasSize(1);
        assertThat(selectedId(p)).isEqualTo(fresh);
    }

    @Test
    @DisplayName("切项目后 resetForProject：清空并恢复该项目上次会话；重启后自动回到上次会话")
    void resetForProjectAndRestart() throws Exception {
        AgentApiClient c = client(a);
        ActiveAnalysisPanel p = panel(c);
        String sidA = c.getCurrentSessionId();
        send(p, a.sessions(), "A-WORK");
        javax.swing.JTextArea passivePrompt = new javax.swing.JTextArea("被动提示词设置");
        SwingUtilities.invokeAndWait(() -> {
            p.setActiveMode(false, passivePrompt);
            p.setActiveMode(true, null);
            p.getPromptArea().setText("已保存的主动提示词");
        });

        c.bindProject(b);
        SwingUtilities.invokeAndWait(p::resetForProject);
        assertThat(combo(p).getItemCount()).isZero();
        assertThat(timelineEmpty(p)).isTrue();
        // H1 回归：提示词是全局设置，切项目不得清空（否则启动/切换后被保存成空）
        assertThat(p.getPromptArea().getText()).isEqualTo("已保存的主动提示词");
        assertThat(passivePrompt.getText()).isEqualTo("被动提示词设置");

        c.bindProject(a);
        SwingUtilities.invokeAndWait(p::resetForProject);
        assertThat(c.getCurrentSessionId()).isEqualTo(sidA);
        assertThat(selectedId(p)).isEqualTo(sidA);
        assertThat(timelineEmpty(p)).isFalse();

        // 重启：新 ProjectManager / 新客户端 / 新面板
        String idA = a.id();
        c.shutdownForUnload();
        pm.close();
        pm = new ProjectManager(tmp.resolve("ws"), m -> { });
        ProjectContext a2 = pm.switchTo(idA);
        AgentApiClient c2 = client(a2);
        ActiveAnalysisPanel p2 = panel(c2);
        assertThat(c2.getCurrentSessionId()).isEqualTo(sidA);
        assertThat(selectedId(p2)).isEqualTo(sidA);
        assertThat(timelineEmpty(p2)).isFalse();
        send(p2, a2.sessions(), "after-restart");
        assertThat(server.lastBody()).contains("A-WORK");
    }
}
