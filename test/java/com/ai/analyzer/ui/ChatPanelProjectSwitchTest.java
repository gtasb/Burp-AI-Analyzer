package com.ai.analyzer.ui;

import burp.api.montoya.MontoyaApi;
import burp.api.montoya.logging.Logging;
import com.ai.analyzer.core.AgentApiClient;
import com.ai.analyzer.core.AgentConfig.ApiProvider;
import com.ai.analyzer.core.AgentRole;
import com.ai.analyzer.project.ProjectContext;
import com.ai.analyzer.project.ProjectManager;
import com.ai.analyzer.testutil.FakeLlmServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import javax.swing.JTextArea;
import javax.swing.JTextPane;
import javax.swing.SwingUtilities;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 多个 ChatPanel 共享同一 sidebar 客户端时的项目切换。 */
@DisplayName("ChatPanel - 多实例切项目")
class ChatPanelProjectSwitchTest {

    @TempDir
    Path tmp;
    FakeLlmServer server;
    ProjectManager pm;
    ProjectContext a;
    ProjectContext b;
    AgentApiClient client;
    MontoyaApi api;

    @BeforeEach
    void setUp() throws Exception {
        System.setProperty("burp.ai.chatHistoryFile", tmp.resolve("default-history.dat").toString());
        server = new FakeLlmServer();
        pm = new ProjectManager(tmp.resolve("ws"), m -> { });
        a = pm.switchTo(pm.create("A", "", List.of()).id());
        b = pm.switchTo(pm.create("B", "", List.of()).id());
        // B 已有历史
        Files.createDirectories(b.chatHistoryFile().getParent());
        try (ObjectOutputStream oos = new ObjectOutputStream(new FileOutputStream(b.chatHistoryFile().toFile()))) {
            oos.writeObject(new ArrayList<>(List.of(new ChatPanel.ChatMessage("user", "B-OLD-MESSAGE"))));
        }
        api = Mockito.mock(MontoyaApi.class);
        Mockito.when(api.logging()).thenReturn(Mockito.mock(Logging.class));
        client = new AgentApiClient(api, server.baseUrl(), "sk-test", AgentRole.SIDEBAR);
        client.setApiProvider(ApiProvider.OPENAI_COMPATIBLE);
        client.setModel("deepseek-flash");
        client.setEnableMcp(false);
        client.setEnableRagMcp(false);
        client.setEnableChromeMcp(false);
        client.setEnableSearch(false);
        client.setEnableCliTool(false);
        client.bindProject(a);
    }

    @AfterEach
    void tearDown() {
        client.shutdownForUnload();
        server.close();
        pm.close();
        System.clearProperty("burp.ai.chatHistoryFile");
    }

    static void edt() throws Exception {
        for (int i = 0; i < 3; i++) SwingUtilities.invokeAndWait(() -> { });
    }

    static String text(ChatPanel p) throws Exception {
        Field f = ChatPanel.class.getDeclaredField("timeline");
        f.setAccessible(true);
        com.ai.analyzer.ui.active.ChatTimeline tl =
                (com.ai.analyzer.ui.active.ChatTimeline) f.get(p);
        String[] out = new String[1];
        SwingUtilities.invokeAndWait(() -> out[0] = tl.dumpText());
        return out[0];
    }

    static int count(String hay, String needle) {
        int n = 0;
        for (int i = hay.indexOf(needle); i >= 0; i = hay.indexOf(needle, i + 1)) n++;
        return n;
    }

    @SuppressWarnings("unchecked")
    static List<ChatPanel.ChatMessage> readHistory(Path file) throws Exception {
        try (ObjectInputStream ois = new ObjectInputStream(new FileInputStream(file.toFile()))) {
            return (List<ChatPanel.ChatMessage>) ois.readObject();
        }
    }

    ChatPanel[] panels() throws Exception {
        ChatPanel[] ps = new ChatPanel[2];
        SwingUtilities.invokeAndWait(() -> {
            ps[0] = new ChatPanel(api, client);
            ps[1] = new ChatPanel(api, client);
        });
        edt();
        return ps;
    }

    @Test
    @DisplayName("切项目：待保存内容写回旧项目；两个面板都换成新项目历史且不重复；切回正确")
    void switchReloadsAllPanels() throws Exception {
        ChatPanel[] ps = panels();
        Method share = ChatPanel.class.getDeclaredMethod("appendToChatAndShare", String.class, String.class, boolean.class);
        share.setAccessible(true);
        SwingUtilities.invokeAndWait(() -> {
            try {
                share.invoke(ps[0], "你", "A-NEW-MESSAGE", true);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        edt();
        assertThat(text(ps[0])).contains("A-NEW-MESSAGE");
        assertThat(text(ps[1])).contains("A-NEW-MESSAGE");

        // 与 AIAnalyzerTab 一样在非 EDT 线程切换（保存防抖尚未触发）
        Thread t = new Thread(() -> client.bindProject(b));
        t.start();
        t.join(5_000);
        edt();

        assertThat(readHistory(a.chatHistoryFile())).extracting(ChatPanel.ChatMessage::getContent)
                .as("切换前 flush 到产生内容的项目").containsExactly("A-NEW-MESSAGE");
        for (ChatPanel p : ps) {
            String s = text(p);
            assertThat(s).doesNotContain("A-NEW-MESSAGE");
            assertThat(count(s, "B-OLD-MESSAGE")).as("只加载一次").isEqualTo(1);
        }
        assertThat(readHistory(b.chatHistoryFile())).extracting(ChatPanel.ChatMessage::getContent)
                .containsExactly("B-OLD-MESSAGE");

        client.bindProject(a);
        edt();
        for (ChatPanel p : ps) {
            String s = text(p);
            assertThat(count(s, "A-NEW-MESSAGE")).isEqualTo(1);
            assertThat(s).doesNotContain("B-OLD-MESSAGE");
        }
        SwingUtilities.invokeAndWait(() -> {
            ps[0].dispose();
            ps[1].dispose();
        });
    }

    @Test
    @DisplayName("A 面板的迟到 done 不写进新项目历史；在途流及时返回")
    void lateDoneDoesNotLeak() throws Exception {
        ChatPanel[] ps = panels();
        server.hangMarker = "HANG-ME";
        server.replyText = "LATE-REPLY";
        Field input = ChatPanel.class.getDeclaredField("inputField");
        input.setAccessible(true);
        Method send = ChatPanel.class.getDeclaredMethod("sendMessage");
        send.setAccessible(true);
        SwingUtilities.invokeAndWait(() -> {
            try {
                ((JTextArea) input.get(ps[0])).setText("HANG-ME 请分析");
                send.invoke(ps[0]);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        assertThat(server.awaitHanging(30_000)).isTrue();
        long t0 = System.currentTimeMillis();
        Thread t = new Thread(() -> client.bindProject(b));
        t.start();
        t.join(5_000);
        long deadline = System.currentTimeMillis() + 3_000;
        while (client.isAnalysisInFlight() && System.currentTimeMillis() < deadline) Thread.sleep(20);
        assertThat(client.isAnalysisInFlight()).isFalse();
        assertThat(System.currentTimeMillis() - t0).isLessThan(3_000);
        server.release();
        Thread.sleep(500);
        edt();

        assertThat(client.getSharedChatUiHistorySnapshot()).noneMatch(e -> String.valueOf(e[1]).contains("LATE-REPLY")
                || String.valueOf(e[1]).contains("HANG-ME"));
        for (ChatPanel p : ps) {
            assertThat(text(p)).doesNotContain("LATE-REPLY").doesNotContain("HANG-ME").contains("B-OLD-MESSAGE");
        }
        // 等防抖窗口过去，B 的文件仍不含 A 的内容
        Thread.sleep(2_500);
        edt();
        assertThat(readHistory(b.chatHistoryFile())).extracting(ChatPanel.ChatMessage::getContent)
                .containsExactly("B-OLD-MESSAGE");
        // A 的用户消息写回了 A
        assertThat(readHistory(a.chatHistoryFile())).extracting(ChatPanel.ChatMessage::getContent)
                .anyMatch(c -> c.contains("HANG-ME"));
        SwingUtilities.invokeAndWait(() -> {
            ps[0].dispose();
            ps[1].dispose();
        });
    }

    @Test
    @DisplayName("M4：Burp Output 只收事件类型/长度，参数与思考全文只在面板调试区")
    void outputGetsNoSecrets() throws Exception {
        Logging logging = Mockito.mock(Logging.class);
        Mockito.when(api.logging()).thenReturn(logging);
        ChatPanel[] ps = panels();
        Field tl = ChatPanel.class.getDeclaredField("timeline");
        tl.setAccessible(true);
        com.ai.analyzer.ui.active.ChatTimeline timeline =
                (com.ai.analyzer.ui.active.ChatTimeline) tl.get(ps[0]);
        Method behavior = ChatPanel.class.getDeclaredMethod("handleModelBehavior", String.class);
        behavior.setAccessible(true);
        Method flush = ChatPanel.class.getDeclaredMethod("flushThinking");
        flush.setAccessible(true);
        SwingUtilities.invokeAndWait(() -> {
            try {
                ps[0].currentBlock = timeline.startAssistant("AI助手");
                timeline.finishAssistant();
                behavior.invoke(ps[0], "THINKING|SECRET-THINKING Cookie: sid=abc");
                flush.invoke(ps[0]);
                behavior.invoke(ps[0], "TOOL_START|curl|{\"headers\":\"Cookie: SECRET-COOKIE\"}");
                behavior.invoke(ps[0], "TOOL_END|curl|failed|false");
                behavior.invoke(ps[0], "OTHER|SECRET-DETAIL");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        edt();
        org.mockito.ArgumentCaptor<String> out = org.mockito.ArgumentCaptor.forClass(String.class);
        Mockito.verify(logging, Mockito.atLeastOnce()).logToOutput(out.capture());
        assertThat(out.getAllValues()).noneMatch(m -> m.contains("SECRET"));
        assertThat(out.getAllValues()).anyMatch(m -> m.contains("调用工具: curl") && m.contains("字符"));
        // 参数与思考全文只进本地时间线（工具行/思考行），不写 Burp Output
        assertThat(timeline.dumpText()).contains("SECRET-COOKIE").contains("SECRET-THINKING");
        SwingUtilities.invokeAndWait(() -> {
            ps[0].dispose();
            ps[1].dispose();
        });
    }

    @Test
    @DisplayName("L5：历史文件只反序列化白名单类，含其它类时隔离且不加载")
    void historyDeserializationFiltered() throws Exception {
        java.util.List<Object> evil = new ArrayList<>();
        evil.add(new java.util.HashMap<String, String>(java.util.Map.of("k", "EVIL")));
        try (ObjectOutputStream oos = new ObjectOutputStream(new FileOutputStream(a.chatHistoryFile().toFile()))) {
            oos.writeObject(evil);
        }
        client.bindProject(b);
        client.bindProject(a); // 新 epoch，面板创建时从 A 的文件加载
        ChatPanel[] ps = panels();
        assertThat(client.getSharedChatUiHistorySnapshot()).isEmpty();
        try (var files = Files.list(a.chatHistoryFile().getParent())) {
            assertThat(files.map(f -> f.getFileName().toString()))
                    .anyMatch(n -> n.startsWith("chat-history.dat.corrupt-"));
        }
        // 正常文件仍可读
        assertThat(ChatPanel.HISTORY_FILTER).isNotNull();
        SwingUtilities.invokeAndWait(() -> {
            ps[0].dispose();
            ps[1].dispose();
        });
    }
}
