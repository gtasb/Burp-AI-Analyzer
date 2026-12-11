package com.ai.analyzer.agent.organizer;

import com.ai.analyzer.core.AgentApiClient;
import com.ai.analyzer.core.AgentRole;
import com.ai.analyzer.project.ProjectContext;
import com.ai.analyzer.project.ProjectManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** 整理循环的代数与项目归属：旧轮不投递、跨项目不续跑、报告落原项目。 */
@DisplayName("OrganizerCoordinator - 代数与项目归属")
class OrganizerCoordinatorProjectTest {

    @TempDir
    Path tmp;
    ProjectManager pm;
    ProjectContext a;
    ProjectContext b;

    /** 不连模型的整理客户端：runTurn 卡在门闩上，结束时按预设给出决策。 */
    static final class FakeOrganizer extends AgentApiClient {
        final OrganizerTool tool = new OrganizerTool(null, null);
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch proceed = new CountDownLatch(1);
        volatile ProjectContext current;
        volatile boolean continueDecision;
        volatile String instructionText = "去测 /next";
        volatile String gapsText = "";
        volatile Runnable duringTurn = () -> { };

        FakeOrganizer(ProjectContext ctx) {
            super(null, "http://localhost", "k", AgentRole.ORGANIZER);
            current = ctx;
        }

        @Override
        public ProjectContext project() {
            return current;
        }

        @Override
        public OrganizerTool getOrganizerTool() {
            return tool;
        }

        @Override
        public void cancelStreaming() {
            // 模拟「取消没能让模型调用立刻结束」的迟到轮
        }

        @Override
        public String runTurn(String prompt, java.util.function.Consumer<String> onChunk) {
            entered.countDown();
            try {
                proceed.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
            duringTurn.run();
            tool.finish(continueDecision, continueDecision ? instructionText : "", gapsText,
                    continueDecision ? "" : "REPORT-BODY");
            return "done";
        }
    }

    final List<String> continued = new CopyOnWriteArrayList<>();
    final List<OrganizerCoordinator.Report> reports = new CopyOnWriteArrayList<>();
    final List<String> events = new CopyOnWriteArrayList<>();

    OrganizerCoordinator coordinator(FakeOrganizer org) {
        return new OrganizerCoordinator(org, continued::add, reports::add, p -> { }, events::add,
                () -> true, () -> 0);
    }

    AgentApiClient.CompletedRun run(ProjectContext ctx) {
        return new AgentApiClient.CompletedRun(System.currentTimeMillis(), "GET", "https://a.example/x",
                "p", "resp", true, ctx, "active-session-1");
    }

    @BeforeEach
    void setUp() throws Exception {
        pm = new ProjectManager(tmp.resolve("ws"), m -> { });
        a = pm.switchTo(pm.create("A", "", List.of()).id());
        b = pm.switchTo(pm.create("B", "", List.of()).id());
    }

    @AfterEach
    void tearDown() {
        pm.close();
    }

    @Test
    @DisplayName("stop() 后立刻 resetLoop()，旧轮既不续跑也不投报告")
    void stopThenResetDropsOldRound() throws Exception {
        FakeOrganizer org = new FakeOrganizer(a);
        org.continueDecision = true;
        OrganizerCoordinator c = coordinator(org);
        c.onActiveRunCompleted(run(a));
        assertThat(org.entered.await(5, TimeUnit.SECONDS)).isTrue();
        c.stop();
        c.resetLoop();
        org.proceed.countDown();
        assertThat(c.awaitIdle(5_000)).isTrue();
        assertThat(continued).isEmpty();
        assertThat(reports).isEmpty();
    }

    @Test
    @DisplayName("整理期间切到别的项目：不续跑、报告只落盘到原项目，不投递到界面")
    void crossProjectSavesReportToOrigin() throws Exception {
        FakeOrganizer org = new FakeOrganizer(a);
        org.continueDecision = false;
        org.duringTurn = () -> org.current = b;
        OrganizerCoordinator c = coordinator(org);
        c.onActiveRunCompleted(run(a));
        org.proceed.countDown();
        assertThat(c.awaitIdle(5_000)).isTrue();
        assertThat(reports).isEmpty();
        Path dir = a.artifactsDir().resolve("reports");
        assertThat(dir).isDirectory();
        try (var s = Files.list(dir)) {
            List<Path> files = s.toList();
            assertThat(files).hasSize(1);
            assertThat(Files.readString(files.get(0))).contains("REPORT-BODY");
        }
        assertThat(b.artifactsDir().resolve("reports")).doesNotExist();
    }

    @Test
    @DisplayName("整理期间切项目且决策为继续：不续跑")
    void crossProjectDoesNotContinue() throws Exception {
        FakeOrganizer org = new FakeOrganizer(a);
        org.continueDecision = true;
        org.duringTurn = () -> org.current = b;
        OrganizerCoordinator c = coordinator(org);
        c.onActiveRunCompleted(run(a));
        org.proceed.countDown();
        assertThat(c.awaitIdle(5_000)).isTrue();
        assertThat(continued).isEmpty();
    }

    @Test
    @DisplayName("run 来自已切走的项目：整理轮直接跳过")
    void staleProjectRunSkipped() throws Exception {
        FakeOrganizer org = new FakeOrganizer(b);
        OrganizerCoordinator c = coordinator(org);
        c.onActiveRunCompleted(run(a));
        assertThat(c.awaitIdle(5_000)).isTrue();
        assertThat(org.entered.getCount()).as("不应调用整理 agent").isEqualTo(1);
    }

    @Test
    @DisplayName("会话已切换（设置了 activeClient）：不续跑")
    void sessionChangedNoContinue() throws Exception {
        FakeOrganizer org = new FakeOrganizer(a);
        org.continueDecision = true;
        AgentApiClient active = new AgentApiClient(null, "http://localhost", "k", AgentRole.ACTIVE) {
            @Override
            public ProjectContext project() {
                return a;
            }
        };
        OrganizerCoordinator c = coordinator(org);
        c.setActiveClient(active);
        c.onActiveRunCompleted(run(a)); // run.sessionId 与 active 当前 id 不同
        org.proceed.countDown();
        assertThat(c.awaitIdle(5_000)).isTrue();
        assertThat(continued).isEmpty();
    }

    @Test
    @DisplayName("continue=true 但省略 instruction：按 gaps 合成续跑指令（真实驻场日志 2026-12-11）")
    void continueWithoutInstructionUsesGaps() throws Exception {
        FakeOrganizer org = new FakeOrganizer(a);
        org.continueDecision = true;
        org.instructionText = "";
        org.gapsText = "- /api/x 未做未授权测试\n- swagger/actuator 未探测";
        org.proceed.countDown();
        OrganizerCoordinator c = coordinator(org);
        c.onActiveRunCompleted(run(a));
        assertThat(c.awaitIdle(5_000)).isTrue();
        assertThat(continued)
                .as("只给 gaps 不给 instruction 也必须续跑，否则用户看到的是「整理完就停」")
                .hasSize(1);
        assertThat(continued.get(0))
                .contains("/api/x 未做未授权测试")
                .contains("swagger/actuator");
        assertThat(reports).isEmpty();
    }

    @Test
    @DisplayName("正常路径：同项目同会话续跑，结束时报告落本项目并投递")
    void normalPath() throws Exception {
        FakeOrganizer org = new FakeOrganizer(a);
        org.continueDecision = true;
        OrganizerCoordinator c = coordinator(org);
        org.proceed.countDown();
        c.onActiveRunCompleted(run(a));
        assertThat(c.awaitIdle(5_000)).isTrue();
        assertThat(continued).containsExactly("去测 /next");

        FakeOrganizer org2 = new FakeOrganizer(a);
        org2.continueDecision = false;
        org2.proceed.countDown();
        OrganizerCoordinator c2 = coordinator(org2);
        c2.onActiveRunCompleted(run(a));
        assertThat(c2.awaitIdle(5_000)).isTrue();
        assertThat(reports).hasSize(1);
        assertThat(reports.get(0).file()).isNotNull();
        assertThat(reports.get(0).file().startsWith(a.artifactsDir().resolve("reports"))).isTrue();
    }
}
