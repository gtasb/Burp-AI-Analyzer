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
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Loop 模式交接与整理上下文：交接不丢工具轨迹；整理会话不再定期重置，靠台账 + 压缩。 */
@DisplayName("Loop 交接与整理上下文")
class OrganizerLoopContextTest {

    @TempDir
    Path tmp;
    ProjectManager pm;
    ProjectContext ctx;

    @BeforeEach
    void setUp() throws Exception {
        pm = new ProjectManager(tmp.resolve("ws"), m -> { });
        ctx = pm.switchTo(pm.create("A", "", List.of()).id());
    }

    @AfterEach
    void tearDown() {
        pm.close();
    }

    /** 旧实现只交接最后的文字并截断到 20k：埋在工具输出深处的证据会丢。 */
    static RunTranscript bigRun(int calls) {
        RunTranscript t = new RunTranscript();
        t.text("先看登录接口。");
        for (int i = 1; i <= calls; i++) {
            t.toolStart("execute", "");                       // 框架先发空参数
            t.toolStart("execute", "{\"command\":\"curl -s https://a.example/api?id=" + i + "\"}");
            String body = "x".repeat(30_000) + (i == calls ? " SQLSTATE[42000] marker-deep-evidence" : "");
            t.toolEnd("execute", body, i % 7 == 0);
            t.text("第 " + i + " 次请求的分析。");
        }
        t.text("\n结论：id 参数存在报错注入。");
        return t;
    }

    @Test
    @DisplayName("轨迹：空参数开始事件与完整参数合并为一次调用，结束按同名配对")
    void transcriptPairsEvents() {
        RunTranscript t = bigRun(3);
        assertThat(t.toolCount()).isEqualTo(3);
        assertThat(t.toolCalls()).allSatisfy(c -> {
            assertThat(c.ended()).isTrue();
            assertThat(c.args()).contains("curl");
        });
        assertThat(t.conclusion()).isEqualTo("第 3 次请求的分析。\n结论：id 参数存在报错注入。");
    }

    @Test
    @DisplayName("摘要：每次工具调用都有一行（不省略），结论段完整")
    void digestListsEveryCall() {
        RunTranscript t = bigRun(120);
        String d = t.digest(24_000);
        assertThat(d).contains("工具调用 120 次");
        for (int i = 1; i <= 120; i++) {
            assertThat(d).contains("#" + i + " execute");
        }
        assertThat(d).contains("结论：id 参数存在报错注入");
        assertThat(d).contains("#7 execute").contains("失败");
        assertThat(d.length()).isLessThan(40_000);
    }

    /** 不连模型的整理客户端：记录提示词，按轮次给出不同指令。 */
    static final class LoopingOrganizer extends AgentApiClient {
        final OrganizerTool tool = new OrganizerTool(null, null);
        final List<String> prompts = new CopyOnWriteArrayList<>();
        final AtomicInteger resets = new AtomicInteger();
        final ProjectContext ctx;
        volatile int rounds;
        volatile String readBack;

        LoopingOrganizer(ProjectContext ctx, int rounds) {
            super(null, "http://localhost", "k", AgentRole.ORGANIZER);
            this.ctx = ctx;
            this.rounds = rounds;
        }

        @Override
        public ProjectContext project() {
            return ctx;
        }

        @Override
        public OrganizerTool getOrganizerTool() {
            return tool;
        }

        @Override
        public void setOrganizerHandoffFile(java.nio.file.Path handoff) {
            tool.setHandoffFile(handoff);
        }

        @Override
        public void setOrganizerScope(java.util.List<String> roots) {
            // 测试用的假客户端没有真实 GraphTool，忽略作用域
        }

        @Override
        public void startNewSession() {
            resets.incrementAndGet();
        }

        @Override
        public String runTurn(String prompt, java.util.function.Consumer<String> onChunk) {
            prompts.add(prompt);
            int n = prompts.size();
            if (n == 1) {
                readBack = tool.readHandoff(null, null, "marker-deep-evidence", null);
            }
            boolean go = n < rounds;
            tool.finish(go, go ? "第" + n + "轮指令：测 /api/v" + n : "", "缺口-" + n, go ? "" : "REPORT");
            return "ok";
        }
    }

    AgentApiClient.CompletedRun run(RunTranscript t) {
        return new AgentApiClient.CompletedRun(System.currentTimeMillis(), "GET", "https://a.example/api",
                "测这个接口", t.fullText(), true, ctx, "active-session-12345678-aaaa", t);
    }

    @Test
    @DisplayName("交接：完整轨迹落项目目录，提示词带摘要与文件名，深处证据可被整理 agent 读到")
    void handoffIsLossless() throws Exception {
        LoopingOrganizer org = new LoopingOrganizer(ctx, 1);
        List<OrganizerCoordinator.Report> reports = new CopyOnWriteArrayList<>();
        OrganizerCoordinator c = new OrganizerCoordinator(org, s -> { }, reports::add, p -> { }, e -> { },
                () -> true, () -> 0);
        c.onActiveRunCompleted(run(bigRun(5)));
        assertThat(c.awaitIdle(10_000)).isTrue();

        Path dir = ctx.dataDir().resolve("handoffs");
        List<Path> files;
        try (var s = Files.list(dir)) {
            files = s.toList();
        }
        assertThat(files).hasSize(1);
        String content = Files.readString(files.get(0));
        assertThat(content).contains("marker-deep-evidence").contains("SQLSTATE[42000]");
        assertThat(content.length()).as("5 × 30k 的工具输出全部保留").isGreaterThan(150_000);

        String prompt = org.prompts.get(0);
        assertThat(prompt).contains("轨迹摘要").contains(files.get(0).getFileName().toString())
                .contains("organizer_read_handoff").contains("#5 execute");
        assertThat(org.readBack).contains("marker-deep-evidence");
    }

    @Test
    @DisplayName("读取工具只接受同目录文件名，不能穿越")
    void readHandoffRejectsPaths() throws Exception {
        Path dir = Files.createDirectories(tmp.resolve("h"));
        Path cur = Files.writeString(dir.resolve("cur.md"), "a\nb\n");
        Files.writeString(tmp.resolve("secret.md"), "SECRET");
        OrganizerTool tool = new OrganizerTool(null, null);
        tool.setHandoffFile(cur);
        assertThat(tool.readHandoff(null, null, null, "../secret.md")).doesNotContain("SECRET").contains("不合法");
        assertThat(tool.readHandoff(null, null, null, "..\\secret.md")).doesNotContain("SECRET");
        assertThat(tool.readHandoff(2, 1, null, null)).contains("2: b").doesNotContain("1: a");
    }

    @Test
    @DisplayName("12 轮连续循环：整理会话不再被重置，第 12 轮仍看得到第 1 轮的指令")
    void noPeriodicResetLedgerCarriesHistory() throws Exception {
        LoopingOrganizer org = new LoopingOrganizer(ctx, 12);
        OrganizerCoordinator[] holder = new OrganizerCoordinator[1];
        holder[0] = new OrganizerCoordinator(org,
                instruction -> holder[0].onActiveRunCompleted(run(bigRun(1))),
                r -> { }, p -> { }, e -> { }, () -> true, () -> 0);
        holder[0].onActiveRunCompleted(run(bigRun(1)));
        long deadline = System.currentTimeMillis() + 20_000;
        while (org.prompts.size() < 12 && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertThat(holder[0].awaitIdle(10_000)).isTrue();
        assertThat(org.prompts).hasSize(12);
        assertThat(org.resets.get()).as("不再每 10 轮 startNewSession").isZero();
        String last = org.prompts.get(11);
        assertThat(last).contains("循环台账").contains("第1轮指令：测 /api/v1").contains("第11轮指令：测 /api/v11");
    }

    @Test
    @DisplayName("台账长度有上界：超出的轮次只保留计数，最近几轮写全")
    void ledgerIsBounded() {
        LoopLedger l = new LoopLedger();
        RunTranscript t = bigRun(1);
        AgentApiClient.CompletedRun r = run(t);
        for (int i = 1; i <= 200; i++) {
            l.record(i, r, new OrganizerTool.Decision(true, "指令 " + "y".repeat(1_000) + i, "缺口" + i, ""),
                    null, "继续");
        }
        String text = l.render();
        assertThat(l.size()).isEqualTo(LoopLedger.MAX_ENTRIES);
        assertThat(text).contains("更早的 140 轮已归档").contains("第 200 轮").doesNotContain("第 140 轮 ");
        assertThat(text.length()).isLessThan(20_000);
    }

    @Test
    @DisplayName("整理压缩摘要提示词带框架占位符")
    void compactionPromptHasPlaceholder() {
        assertThat(OrganizerCoordinator.COMPACTION_SUMMARY_PROMPT).contains("{messages}").contains("已排除");
    }
}
