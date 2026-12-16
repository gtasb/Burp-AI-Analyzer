package com.ai.analyzer.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("SessionStore - 按项目的会话存储")
class SessionStoreTest {

    private static Path file(Path base) {
        return base.resolve("analysis-runs").resolve("sessions.json");
    }

    @Test
    @DisplayName("create_addTurn_and_list_newest_first")
    void lifecycle(@TempDir Path tempDir) {
        SessionStore store = new SessionStore(tempDir);
        store.createSession("sess-1", "目标 A");
        store.addTurn("sess-1", "目标 A", "GET", "https://a.example/x", "p1", "r1");
        store.addTurn("sess-1", "目标 A", "GET", "https://a.example/x", "p2", "r2");
        store.createSession("sess-2", "目标 B");
        store.addTurn("sess-2", "目标 B", "POST", "https://b.example/y", "p3", "r3");

        List<SessionStore.Session> list = store.list();
        assertThat(list).hasSize(2);
        assertThat(list.get(0).id()).isEqualTo("sess-2");
        assertThat(list.get(0).turnCount()).isEqualTo(1);
        assertThat(list.get(1).id()).isEqualTo("sess-1");
        assertThat(list.get(1).turnCount()).isEqualTo(2);
        assertThat(list.get(1).title()).contains("目标 A");

        SessionStore.SessionDetail detail = store.detail("sess-1");
        assertThat(detail.turns()).hasSize(2);
        assertThat(detail.turns().get(0).prompt()).isEqualTo("p1");
        assertThat(detail.turns().get(1).result()).isEqualTo("r2");
    }

    @Test
    @DisplayName("addTurn_creates_missing_session_and_updates_title")
    void addTurnAutoCreates(@TempDir Path tempDir) {
        SessionStore store = new SessionStore(tempDir);
        store.addTurn("auto-1", "POST /api/login", "POST", "https://c.example/login", "prompt", "result");
        List<SessionStore.Session> list = store.list();
        assertThat(list).hasSize(1);
        assertThat(list.get(0).id()).isEqualTo("auto-1");
        assertThat(list.get(0).title()).contains("/api/login");
        assertThat(list.get(0).turnCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("delete_and_persist_across_new_instance")
    void deleteAndReload(@TempDir Path tempDir) {
        SessionStore store = new SessionStore(tempDir);
        store.createSession("s-keep", "保留");
        store.addTurn("s-keep", "保留", "GET", "https://k.example", "p", "r");
        store.createSession("s-del", "删除");
        store.deleteSession("s-del");
        assertThat(store.list()).extracting(SessionStore.Session::id).containsExactly("s-keep");

        SessionStore reopened = new SessionStore(tempDir);
        assertThat(reopened.list()).hasSize(1);
        assertThat(reopened.detail("s-keep").turns()).hasSize(1);
        assertThat(Files.exists(file(tempDir))).isTrue();
    }

    @Test
    @DisplayName("instances_for_different_projects_are_isolated")
    void isolation(@TempDir Path tempDir) {
        SessionStore a = new SessionStore(tempDir.resolve("A"));
        SessionStore b = new SessionStore(tempDir.resolve("B"));
        a.addTurn("sa", "A", "GET", "https://a.example", "SECRET-A", "r");
        assertThat(b.list()).isEmpty();
        assertThat(b.detail("sa")).isNull();
        b.addTurn("sb", "B", "GET", "https://b.example", "p", "r");
        assertThat(new SessionStore(tempDir.resolve("A")).list())
                .extracting(SessionStore.Session::id).containsExactly("sa");
    }

    @Test
    @DisplayName("constructor_and_reads_do_not_create_directories")
    void noDirOnConstructOrRead(@TempDir Path tempDir) {
        Path base = tempDir.resolve("never");
        SessionStore store = new SessionStore(base);
        assertThat(store.list()).isEmpty();
        assertThat(store.detail("x")).isNull();
        assertThat(base).doesNotExist();
    }

    @Test
    @DisplayName("corrupt_file_is_quarantined_not_overwritten")
    void corruptQuarantined(@TempDir Path tempDir) throws Exception {
        Files.createDirectories(file(tempDir).getParent());
        Files.writeString(file(tempDir), "{not json[", StandardCharsets.UTF_8);

        SessionStore store = new SessionStore(tempDir);
        assertThat(store.list()).isEmpty();
        try (var s = Files.list(file(tempDir).getParent())) {
            List<Path> corrupt = s.filter(p -> p.getFileName().toString().startsWith("sessions.json.corrupt-")).toList();
            assertThat(corrupt).hasSize(1);
            assertThat(Files.readString(corrupt.get(0))).isEqualTo("{not json[");
        }
        // 之后的写入新建干净文件，损坏副本保留
        store.addTurn("s1", "t", "GET", "https://x.example", "p", "r");
        assertThat(new SessionStore(tempDir).list()).hasSize(1);
    }

    @Test
    @DisplayName("writes_are_atomic_no_tmp_left")
    void atomicWrite(@TempDir Path tempDir) throws Exception {
        SessionStore store = new SessionStore(tempDir);
        for (int i = 0; i < 5; i++) {
            store.addTurn("s", "t", "GET", "https://x.example", "p" + i, "r" + i);
        }
        try (var s = Files.list(file(tempDir).getParent())) {
            assertThat(s.map(p -> p.getFileName().toString())).containsExactly("sessions.json");
        }
    }

    @Test
    @DisplayName("migrates_legacy_runs_saving_before_renaming")
    void legacyMigration(@TempDir Path tempDir) throws Exception {
        Path dir = tempDir.resolve("analysis-runs");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("analysis-runs.json"), """
                [
                  {"id":1000,"time":"2026-11-01 10:00:00","method":"GET","url":"https://old.example/a","prompt":"q1","result":"r1"},
                  {"id":120000,"time":"2026-11-01 10:02:00","method":"GET","url":"https://old.example/b","prompt":"q2","result":"r2"},
                  {"id":9000000000,"time":"2026-11-03 18:00:00","method":"POST","url":"https://other.example/c","prompt":"q3","result":"r3"}
                ]
                """);

        SessionStore store = new SessionStore(tempDir);
        List<SessionStore.Session> list = store.list();
        assertThat(list).hasSize(2);
        SessionStore.SessionDetail older = store.detail(list.get(1).id());
        assertThat(older.turns()).extracting(SessionStore.Turn::prompt).containsExactly("q1", "q2");
        assertThat(store.detail(list.get(0).id()).turns()).extracting(SessionStore.Turn::prompt).containsExactly("q3");
        assertThat(dir.resolve("analysis-runs.json.bak")).exists();
        assertThat(dir.resolve("analysis-runs.json")).doesNotExist();
        // 迁移结果已经落盘：新实例（重启）直接读 sessions.json，不依赖旧文件
        assertThat(dir.resolve("sessions.json")).exists();
        assertThat(new SessionStore(tempDir).list()).hasSize(2);
    }

    @Test
    @DisplayName("unparseable_legacy_file_is_left_untouched")
    void badLegacyKept(@TempDir Path tempDir) throws Exception {
        Path dir = tempDir.resolve("analysis-runs");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("analysis-runs.json"), "garbage");
        assertThat(new SessionStore(tempDir).list()).isEmpty();
        assertThat(dir.resolve("analysis-runs.json")).exists();
        assertThat(dir.resolve("analysis-runs.json.bak")).doesNotExist();
    }

    @Test
    @DisplayName("close_discards_writes_and_never_recreates_file")
    void closeDiscards(@TempDir Path tempDir) throws Exception {
        SessionStore store = new SessionStore(tempDir);
        store.addTurn("s1", "t", "GET", "https://x.example", "p", "r");
        // 模拟项目目录被移入回收站
        Path moved = tempDir.resolveSibling(tempDir.getFileName() + "-trash");
        store.close();
        Files.move(tempDir.resolve("analysis-runs"), moved);
        try {
            store.addTurn("s1", "t", "GET", "https://x.example", "p2", "r2");
            store.createSession("s2", "x");
            store.deleteSession("s1");
            store.clear();
            assertThat(tempDir.resolve("analysis-runs")).doesNotExist();
        } finally {
            try (var w = Files.walk(moved)) {
                w.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    @Test
    @DisplayName("trim_drops_least_recent_and_never_the_protected_session")
    void trimProtectsCurrent(@TempDir Path tempDir) throws Exception {
        SessionStore store = new SessionStore(tempDir);
        store.createSession("current", "当前");
        store.protect("current");
        for (int i = 0; i < SessionStore.MAX_SESSIONS + 3; i++) {
            store.createSession("s-" + i, "t" + i);
        }
        List<String> ids = store.list().stream().map(SessionStore.Session::id).toList();
        assertThat(ids).hasSize(SessionStore.MAX_SESSIONS);
        assertThat(ids).contains("current");
        // 最近写入的必然保留
        assertThat(ids).contains("s-" + (SessionStore.MAX_SESSIONS + 2));
    }

    @Test
    @DisplayName("多会话并行：多个受保护会话同时保留，解除保护后可被淘汰")
    void multipleProtectedSessions(@TempDir Path tempDir) {
        SessionStore store = new SessionStore(tempDir);
        store.createSession("open-a", "A");
        store.createSession("open-b", "B");
        store.protect("open-a");
        store.protect("open-b");
        for (int i = 0; i < SessionStore.MAX_SESSIONS + 5; i++) {
            store.createSession("s-" + i, "t" + i);
        }
        List<String> ids = store.list().stream().map(SessionStore.Session::id).toList();
        assertThat(ids).contains("open-a", "open-b");
        // 解除保护后，它不是最新写入的，再触发淘汰就会被删
        store.unprotect("open-a");
        for (int i = 0; i < 3; i++) {
            store.createSession("later-" + i, "later");
        }
        List<String> after = store.list().stream().map(SessionStore.Session::id).toList();
        assertThat(after).contains("open-b").doesNotContain("open-a");
    }

    @Test
    @DisplayName("自动标题定型后不再被轮次标题覆盖，手动重命名优先级最高")
    void titleLockedSemantics(@TempDir Path tempDir) {
        SessionStore store = new SessionStore(tempDir);
        store.createSession("sess", "自由对话 10:00");
        // 未定型：addTurn 的标题会生效
        store.addTurn("sess", "GET https://a/1", "GET", "https://a/1", "p", "r");
        assertThat(store.detail("sess").session().title()).isEqualTo("GET https://a/1");
        // AI 自动标题：成功后定型
        store.autoTitleSession("sess", "登录接口加密绕过");
        assertThat(store.detail("sess").session().title()).isEqualTo("登录接口加密绕过");
        assertThat(store.detail("sess").session().titleLocked()).isTrue();
        // 之后的轮次标题不再覆盖
        store.addTurn("sess", "POST https://a/2", "POST", "https://a/2", "p2", "r2");
        assertThat(store.detail("sess").session().title()).isEqualTo("登录接口加密绕过");
        // 已定型后再 autoTitle 无效，手动重命名有效
        store.autoTitleSession("sess", "不应生效");
        assertThat(store.detail("sess").session().title()).isEqualTo("登录接口加密绕过");
        store.renameSession("sess", "  我的会话  ");
        assertThat(store.detail("sess").session().title()).isEqualTo("我的会话");
    }
}
