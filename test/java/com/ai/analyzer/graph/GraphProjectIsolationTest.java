package com.ai.analyzer.graph;

import burp.api.montoya.http.HttpService;
import burp.api.montoya.http.message.HttpRequestResponse;
import burp.api.montoya.http.message.requests.HttpRequest;
import com.ai.analyzer.graph.GraphTypes.Node;
import com.ai.analyzer.graph.GraphTypes.NodeType;
import com.ai.analyzer.project.ProjectContext;
import com.ai.analyzer.project.ProjectManager;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 资产图谱按项目实例化：实例隔离、终态关闭、迟到写入不复活、白名单不可绕过。 */
@DisplayName("GraphStore - 按项目实例隔离")
class GraphProjectIsolationTest {

    @TempDir
    Path tmp;

    private static HttpRequestResponse rr(String host, String path) {
        HttpRequestResponse rr = mock(HttpRequestResponse.class);
        HttpRequest req = mock(HttpRequest.class);
        HttpService svc = mock(HttpService.class);
        when(rr.request()).thenReturn(req);
        when(req.method()).thenReturn("GET");
        when(req.url()).thenReturn("https://" + host + path);
        when(req.bodyToString()).thenReturn("");
        when(req.httpService()).thenReturn(svc);
        when(svc.host()).thenReturn(host);
        when(svc.port()).thenReturn(443);
        when(svc.secure()).thenReturn(true);
        return rr;
    }

    @Test
    @DisplayName("构造不建目录/文件；首次读写才懒开库")
    void constructor_is_lazy() {
        Path base = tmp.resolve("not-yet");
        GraphStore store = new GraphStore(base);
        assertThat(store.dbFile()).isEqualTo(base.toAbsolutePath().resolve("knowledge-graph.db"));
        assertThat(base).doesNotExist();
        store.close();
        assertThat(base).doesNotExist();
    }

    @Test
    @DisplayName("两个实例互不可见")
    void two_stores_are_isolated() {
        GraphStore a = new GraphStore(tmp.resolve("a"));
        GraphStore b = new GraphStore(tmp.resolve("b"));
        try {
            a.observe(rr("a.example", "/api/a"));
            b.observe(rr("b.example", "/api/b"));
            a.addNote("https://a.example:443", null, "only in a", "note", "human", "human");

            assertThat(a.listRoots()).containsExactly("https://a.example:443");
            assertThat(b.listRoots()).containsExactly("https://b.example:443");
            assertThat(b.listNotes("https://a.example:443", 0)).isEmpty();
            assertThat(b.findInterfaces("https://a.example:443", null, null, null)).contains("未找到");
            assertThat(Files.exists(tmp.resolve("a/knowledge-graph.db"))).isTrue();
            assertThat(Files.exists(tmp.resolve("b/knowledge-graph.db"))).isTrue();
        } finally {
            a.close();
            b.close();
        }
    }

    @Test
    @DisplayName("close 终态：读抛明确异常、observe 丢弃、目录移走后写入不复活")
    void close_is_terminal_and_never_recreates() throws Exception {
        Path base = tmp.resolve("proj");
        GraphStore store = new GraphStore(base);
        store.observe(rr("t.example", "/api/x"));
        GraphTool tool = new GraphTool(store, "late-agent");
        store.close();
        store.close(); // 可重复

        // 模拟项目删除：目录移入回收站
        Path trash = tmp.resolve("trash");
        Files.move(base, trash);

        store.observe(rr("t.example", "/api/late"));
        assertThat(store.recordAnalysisFact("GET", "https://t.example/api/x", "s", "id")).startsWith("跳过");
        assertThatThrownBy(store::listRoots).isInstanceOf(GraphClosedException.class);
        assertThatThrownBy(() -> store.listNodes("https://t.example:443", 10)).isInstanceOf(GraphClosedException.class);
        assertThatThrownBy(() -> store.addNote("https://t.example:443", null, "x", "note", "h", "h"))
                .isInstanceOf(GraphClosedException.class);
        assertThatThrownBy(() -> store.getNode(1)).isInstanceOf(GraphClosedException.class);
        // 持有旧引用的 agent 工具：返回明确错误文本，不抛穿
        assertThat(tool.addNote("late", "https://t.example:443", null, "note")).contains("已关闭");
        assertThat(tool.upsertObservation("INTERFACE", "https://t.example/api/y", "https://t.example:443", null))
                .contains("已关闭");
        assertThat(tool.overview("https://t.example:443")).contains("已关闭");
        // releaseFile 不能让已关闭的实例复活
        store.releaseFile();
        store.observe(rr("t.example", "/api/late2"));

        assertThat(base).doesNotExist();
        assertThat(trash.resolve("knowledge-graph.db")).exists();
    }

    @Test
    @DisplayName("releaseFile 只释放句柄：库文件可删，之后懒重开")
    void release_file_allows_delete_then_reopen() throws Exception {
        Path base = tmp.resolve("cache");
        GraphStore store = new GraphStore(base);
        try {
            store.observe(rr("c.example", "/api/a"));
            store.releaseFile();
            Files.delete(store.dbFile()); // Windows 下句柄未释放会失败
            Files.deleteIfExists(base.resolve("knowledge-graph.db-wal"));
            Files.deleteIfExists(base.resolve("knowledge-graph.db-shm"));
            assertThat(store.listRoots()).isEmpty();
            store.observe(rr("c.example", "/api/b"));
            assertThat(store.listRoots()).containsExactly("https://c.example:443");
        } finally {
            store.close();
        }
    }

    @Test
    @DisplayName("并发 observe + GraphTool 写入 + close：无异常逃逸")
    void concurrent_observe_and_close() throws Exception {
        for (int round = 0; round < 5; round++) {
            Path base = tmp.resolve("race-" + round);
            GraphStore store = new GraphStore(base);
            GraphTool tool = new GraphTool(store, "race");
            Queue<Throwable> escaped = new ConcurrentLinkedQueue<>();
            CountDownLatch start = new CountDownLatch(1);
            AtomicInteger done = new AtomicInteger();
            List<Thread> threads = new java.util.ArrayList<>();
            for (int t = 0; t < 6; t++) {
                final int id = t;
                Thread th = new Thread(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < 40; i++) {
                            store.observe(rr("r" + id + ".example", "/api/" + i + "?q=1"));
                            tool.addNote("n" + i, "https://r" + id + ".example:443", null, "note");
                            tool.recordAnalysisFact("GET", "https://r" + id + ".example/api/" + i, "s");
                            tool.getNotes("https://r" + id + ".example:443", 0);
                        }
                    } catch (Throwable e) {
                        escaped.add(e);
                    } finally {
                        done.incrementAndGet();
                    }
                });
                threads.add(th);
                th.start();
            }
            start.countDown();
            Thread.sleep(30 + round * 20L);
            store.close();
            for (Thread th : threads) th.join(TimeUnit.SECONDS.toMillis(30));
            assertThat(done.get()).isEqualTo(6);
            assertThat(escaped).isEmpty();
            // 关闭后目录可以移走（句柄已全部释放），移走后迟到写入不复活
            Path moved = tmp.resolve("race-trash-" + round);
            Files.move(base, moved);
            store.observe(rr("r0.example", "/api/after"));
            assertThat(base).doesNotExist();
        }
    }

    @Test
    @DisplayName("切换项目期间，持旧 GraphTool 的写入落在旧项目库")
    void old_tool_writes_to_old_project_after_switch() throws Exception {
        try (ProjectManager pm = new ProjectManager(tmp.resolve("ws"), s -> { })) {
            ProjectContext first = pm.current();
            GraphTool oldTool = new GraphTool(first.graph(), "active");
            var other = pm.create("另一个项目", "", List.of());
            ProjectContext second = pm.switchTo(other.id());
            assertThat(second.graph()).isNotSameAs(first.graph());

            oldTool.upsertObservation("INTERFACE", "https://old.example/api/late", "https://old.example:443", null);
            oldTool.addNote("迟到的发现", "https://old.example:443", null, "finding");

            assertThat(first.graph().listRoots()).contains("https://old.example:443");
            assertThat(first.graph().listNotes("https://old.example:443", 0)).hasSize(1);
            assertThat(second.graph().listRoots()).doesNotContain("https://old.example:443");
            assertThat(second.graph().dbFile()).isNotEqualTo(first.graph().dbFile());
        }
    }

    @Test
    @DisplayName("大图开库：2 万边修复走索引且只跑一次，<3s")
    void large_graph_opens_fast() throws Exception {
        Path base = tmp.resolve("big");
        Path db = base.resolve("knowledge-graph.db");
        new GraphDatabase(db.toString()).close(); // 建表
        int nodes = 20_000;
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db)) {
            c.setAutoCommit(false);
            String root = "https://big.example:443";
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO graph_nodes(id, root_id, type, name, canonical_key, properties, status, confidence)"
                            + " VALUES(?,?,?,?,?,'{}','OBSERVED',1.0)")) {
                for (int i = 1; i <= nodes; i++) {
                    ps.setLong(1, i);
                    ps.setString(2, root);
                    ps.setString(3, "INTERFACE");
                    ps.setString(4, "GET /api/" + i);
                    ps.setString(5, root + "|GET|/api/" + i);
                    ps.addBatch();
                }
                ps.executeBatch();
            }
            try (PreparedStatement ps = c.prepareStatement(
                    "INSERT INTO graph_edges(root_id, source_node_id, target_node_id, relation_type, status, confidence)"
                            + " VALUES(?,?,?,'RELATED_TO','OBSERVED',1.0)")) {
                for (int i = 1; i <= nodes; i++) {
                    ps.setString(1, root);
                    ps.setLong(2, i);
                    ps.setLong(3, i % nodes + 1);
                    ps.addBatch();
                }
                // 3 条脏边：跨 root、悬空端点、自环
                ps.setString(1, "https://other.example:443"); ps.setLong(2, 1); ps.setLong(3, 2); ps.addBatch();
                ps.setString(1, root); ps.setLong(2, 1); ps.setLong(3, 999_999); ps.addBatch();
                ps.setString(1, root); ps.setLong(2, 5); ps.setLong(3, 5); ps.addBatch();
                ps.executeBatch();
            }
            try (Statement st = c.createStatement()) {
                st.execute("PRAGMA user_version=0"); // 模拟升级前的库
            }
            c.commit();
        }

        long t0 = System.nanoTime();
        GraphStore store = new GraphStore(base);
        List<String> roots = store.listRoots();
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertThat(roots).isEmpty();
        assertThat(ms).as("first open with repair took %d ms", ms).isLessThan(3000);
        assertThat(store.listEdges("https://big.example:443", 50_000)).hasSize(nodes);
        store.close();

        // 修复只跑一次：再插入脏边后重开，不会再被扫描删除
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + db); Statement st = c.createStatement()) {
            st.execute("INSERT INTO graph_edges(root_id, source_node_id, target_node_id, relation_type, status, confidence)"
                    + " VALUES('https://big.example:443', 7, 7, 'RELATED_TO', 'OBSERVED', 1.0)");
        }
        long t1 = System.nanoTime();
        GraphStore again = new GraphStore(base);
        int edges = again.listEdges("https://big.example:443", 50_000).size();
        long ms2 = (System.nanoTime() - t1) / 1_000_000;
        again.close();
        assertThat(edges).isEqualTo(nodes + 1);
        assertThat(ms2).isLessThan(3000);
        System.out.println("[large_graph_opens_fast] first open " + ms + " ms, reopen+list " + ms2 + " ms");
    }

    @Test
    @DisplayName("白名单不可按 id / interface_id / INTERFACE name 绕过")
    void scope_cannot_be_bypassed() {
        GraphStore store = new GraphStore(tmp.resolve("scope"));
        try {
            store.observe(rr("allowed.example", "/api/ok"));
            store.observe(rr("other.example", "/api/secret"));
            long otherIface = id(store.findInterfaces("https://other.example:443", null, null, null));
            long okIface = id(store.findInterfaces("https://allowed.example:443", null, null, null));
            String hypo = store.addHypothesis(otherIface, "RELATED_TO", "FUNCTION", "f", 0.5, "r");
            long otherEdge = Long.parseLong(hypo.replaceAll(".*edge=(\\d+).*", "$1"));

            GraphTool tool = new GraphTool(store, "organizer", List.of("https://allowed.example:443"));
            String deny = "不在本次会话的范围内";
            assertThat(tool.getSubgraph(otherIface, 1, null, true)).contains(deny);
            assertThat(tool.getInterface(otherIface)).contains(deny);
            assertThat(tool.addHypothesis(otherIface, "RELATED_TO", "FUNCTION", "x", 0.5, "r")).contains(deny);
            assertThat(tool.confirmHypothesis(otherEdge, "e", null)).contains(deny);
            assertThat(tool.rejectHypothesis(otherEdge)).contains(deny);
            assertThat(tool.assessNode(otherIface, "high", "a", null)).contains(deny);
            // interface_id 指向他站，root 填允许的站点
            assertThat(tool.upsertFingerprint("Nginx", "https://allowed.example:443", otherIface, null, null, "e", 0.8))
                    .contains(deny);
            assertThat(tool.addFeature("swagger", null, otherIface, null, null, 0.7)).contains(deny);
            assertThat(tool.addBackendHypothesis("Spring", "https://allowed.example:443", otherIface, null, 0.6))
                    .contains(deny);
            assertThat(tool.addNote("x", "https://allowed.example:443", otherIface, "note")).contains(deny);
            // INTERFACE 的 name 给他站完整 URL，root 填允许的站点
            assertThat(tool.upsertObservation("INTERFACE", "https://other.example/api/new",
                    "https://allowed.example:443", null)).contains(deny);
            assertThat(tool.upsertObservation("INTERFACE", "POST https://other.example/api/new2",
                    "https://allowed.example:443", null)).contains(deny);
            assertThat(store.findInterfaces("https://other.example:443", "new", null, null)).contains("未找到");

            // 合法调用不受影响
            assertThat(tool.getInterface(okIface)).doesNotContain(deny);
            assertThat(tool.upsertObservation("INTERFACE", "POST /api/ok2", "https://allowed.example:443", null))
                    .doesNotContain(deny);
            assertThat(tool.addNote("ok", null, okIface, "note")).contains("已写入笔记");
            assertThat(tool.upsertObservation("INTERFACE", "https://allowed.example/api/ok3",
                    "https://allowed.example", null)).doesNotContain(deny);

            // 不设 scope = 不限制（语义保持）
            GraphTool open = new GraphTool(store, "free");
            assertThat(open.getInterface(otherIface)).doesNotContain(deny);
        } finally {
            store.close();
        }
    }

    @Test
    @DisplayName("笔记订阅可取消；close 后不再投递")
    void note_subscription_handle() throws Exception {
        GraphStore store = new GraphStore(tmp.resolve("notes"));
        AtomicInteger hits = new AtomicInteger();
        CountDownLatch first = new CountDownLatch(1);
        Runnable cancel = store.subscribeNotes(n -> {
            hits.incrementAndGet();
            first.countDown();
        });
        store.observe(rr("n.example", "/"));
        store.addNote("https://n.example:443", null, "one", "note", "h", "h");
        assertThat(first.await(5, TimeUnit.SECONDS)).isTrue();
        cancel.run();
        store.addNote("https://n.example:443", null, "two", "note", "h", "h");
        Thread.sleep(200);
        assertThat(hits.get()).isEqualTo(1);

        AtomicInteger late = new AtomicInteger();
        store.subscribeNotes(n -> late.incrementAndGet());
        store.close();
        assertThat(store.subscribeNotes(n -> late.incrementAndGet())).isNotNull();
        Thread.sleep(100);
        assertThat(late.get()).isZero();
    }

    @Test
    @DisplayName("旧 Notebook 导入：只有 notebooks/ 存在才触发，每实例最多一次")
    void legacy_notebook_import_once_per_instance() throws Exception {
        Path base = tmp.resolve("legacy");
        // 先有真实 root，再放 notebooks
        GraphStore seed = new GraphStore(base);
        seed.observe(rr("legacy.example", "/"));
        seed.close();
        Path nb = Files.createDirectories(base.resolve("notebooks"));
        Path md = nb.resolve("legacy.example.md");
        Files.writeString(md, "<!-- nb:entry v=3 agent=human type=note hash=ab time=2026-01-01T00:00:00 -->\n"
                + "## 标题\n旧笔记正文\n", StandardCharsets.UTF_8);

        GraphStore store = new GraphStore(base);
        try {
            List<Node> notes = store.listNotes("https://legacy.example:443", 0);
            assertThat(notes).hasSize(1);
            assertThat(notes.get(0).prop("content")).isEqualTo("旧笔记正文");
            assertThat(md).doesNotExist();
            // 同实例 releaseFile 后重开不再导入
            Files.writeString(md, "<!-- nb:entry v=4 agent=human type=note hash=cd time=2026-01-01T00:00:00 -->\n"
                    + "## t\n第二条\n", StandardCharsets.UTF_8);
            store.releaseFile();
            assertThat(store.listNotes("https://legacy.example:443", 0)).hasSize(1);
            assertThat(md).exists();
        } finally {
            store.close();
        }
        // 没有 notebooks/ 的目录：不产生任何 notebooks 目录
        GraphStore plain = new GraphStore(tmp.resolve("plain"));
        plain.listRoots();
        plain.close();
        assertThat(tmp.resolve("plain/notebooks")).doesNotExist();
        assertThat(store.isClosed()).isTrue();
        assertThat(NodeType.NOTE).isNotNull();
    }

    private static long id(String findOutput) {
        return Long.parseLong(findOutput.lines().findFirst().orElseThrow().replaceAll(".*node=(\\d+).*", "$1"));
    }
}
