package com.ai.analyzer.core;

import com.ai.analyzer.project.JsonFiles;
import com.google.gson.reflect.TypeToken;

import java.io.IOException;
import java.lang.reflect.Type;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 主动分析的会话（session）存储：按 session 划分对话历史，供会话下拉切换。
 *
 * <p>每个项目一个实例（{@code ProjectContext.sessions()}），文件在
 * {@code <baseDir>/analysis-runs/sessions.json}。每个会话含若干轮（turn：用户提示 + 主动 agent 产出）。
 * 切换会话时 UI 重放该会话的全部轮次，AgentApiClient.switchSession 切回同一 sessionId 即续聊。
 *
 * <ul>
 *   <li>懒加载：第一次访问时读盘；构造时不建目录。</li>
 *   <li>解析失败的文件改名隔离（{@code *.corrupt-时间戳}），不会被空表覆盖。</li>
 *   <li>写入走 {@link JsonFiles#write}（临时文件 + 原子替换）。</li>
 *   <li>旧 analysis-runs.json 迁移：先把迁移结果落盘为 sessions.json，成功后才把旧文件改名为 .bak。</li>
 *   <li>超过 {@link #MAX_SESSIONS} 时按 lastTime 删最旧的，且不删受保护（当前）会话。</li>
 *   <li>{@link #close()} 之后所有写入丢弃，绝不重建文件。</li>
 * </ul>
 */
public final class SessionStore {

    public static final int MAX_SESSIONS = 30;
    public static final int MAX_TURNS_PER_SESSION = 200;
    public static final int MAX_RESULT_CHARS = 200_000;
    /** 相邻两轮间隔超过该值视为新会话（迁移旧 run 历史时的分组规则） */
    private static final long LEGACY_GROUP_GAP_MS = 60 * 60 * 1000L;

    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Type LIST_TYPE = new TypeToken<List<SessionWithTurns>>() {}.getType();
    private static final Type LEGACY_TYPE = new TypeToken<List<AnalysisRunStore.Run>>() {}.getType();

    private final Object lock = new Object();
    private final Path baseDir;
    /** 落盘结构：session 元数据 + 轮次（按创建顺序；快照按 lastTime 最新在前） */
    private final List<SessionWithTurns> data = new ArrayList<>();
    /** 不可变快照（最新在前）：EDT 读它不等磁盘写 */
    private volatile List<Session> snapshot = List.of();
    private volatile boolean loaded;
    private volatile boolean closed;
    /** trim 时不会被删除的会话（打开/运行中的会话；多会话并行时可能不止一个） */
    private final java.util.Set<String> protectedSessionIds = new java.util.LinkedHashSet<>();

    public SessionStore(Path baseDir) {
        this.baseDir = baseDir == null ? null : baseDir.toAbsolutePath().normalize();
    }

    /** 一轮对话：用户提示 + 主动 agent 产出（不含工具轨迹，回放用）。 */
    public record Turn(long time, String method, String url, String prompt, String result) {
    }

    /**
     * 一个会话：稳定 id（= AgentApiClient 的 sessionId）+ 标题 + 轮次列表。
     *
     * <p>titleLocked 表示标题已定型（用户重命名或 AI 自动生成过），后续轮次不再用
     * 请求 URL 之类的自动标题覆盖。旧 sessions.json 没有该字段时按 false 读入。
     */
    public record Session(String id, String title, String createdTime, String lastTime, int turnCount,
                          boolean titleLocked) {
        public Session(String id, String title, String createdTime, String lastTime, int turnCount) {
            this(id, title, createdTime, lastTime, turnCount, false);
        }

        @Override
        public String toString() {
            return title + "（" + turnCount + " 轮 · " + lastTime + "）";
        }
    }

    /** 会话的完整可回放数据（轮次列表按发生顺序）。 */
    public record SessionDetail(Session session, List<Turn> turns) {
    }

    public Path baseDir() {
        return baseDir;
    }

    /** trim 时保护该会话（通常是当前/打开中的会话）。 */
    public void protect(String sessionId) {
        if (sessionId == null) return;
        synchronized (lock) {
            protectedSessionIds.add(sessionId);
        }
    }

    /** 会话关闭后解除保护（记录仍保留，可被正常淘汰）。 */
    public void unprotect(String sessionId) {
        if (sessionId == null) return;
        synchronized (lock) {
            protectedSessionIds.remove(sessionId);
        }
    }

    /** 之后的写入全部丢弃，绝不重建文件。 */
    public void close() {
        synchronized (lock) {
            closed = true;
        }
    }

    public boolean isClosed() {
        return closed;
    }

    /** 新建会话（新会话按钮）：持久化空会话，返回 session。已存在则返回已有的。 */
    public Session createSession(String sessionId, String firstTitle) {
        String title = firstTitle == null || firstTitle.isBlank() ? "新会话" : firstTitle;
        Session s = new Session(sessionId, truncate(title, 40), now(), now(), 0);
        synchronized (lock) {
            ensureLoadedLocked();
            SessionWithTurns existing = findLocked(sessionId);
            if (existing != null) return existing.session;
            if (closed) return s;
            data.add(new SessionWithTurns(s, new ArrayList<>()));
            trimLocked(sessionId);
            snapshot = snapshotLocked();
            save();
            return s;
        }
    }

    /** 会话结束/标题变化时更新元数据（不存在则忽略）。标题已定型则不覆盖。 */
    public Session touchSession(String sessionId, String title) {
        synchronized (lock) {
            ensureLoadedLocked();
            SessionWithTurns swt = findLocked(sessionId);
            if (swt == null || closed) return swt == null ? null : swt.session;
            String newTitle = swt.session.titleLocked() || title == null || title.isBlank()
                    ? swt.session.title() : truncate(title, 40);
            swt.session = new Session(swt.session.id(), newTitle, swt.session.createdTime(), now(),
                    swt.turns.size(), swt.session.titleLocked());
            snapshot = snapshotLocked();
            save();
            return swt.session;
        }
    }

    /** 用户手动重命名：立即定型，之后的自动标题不再覆盖。 */
    public Session renameSession(String sessionId, String title) {
        if (sessionId == null || title == null || title.isBlank()) return null;
        synchronized (lock) {
            ensureLoadedLocked();
            SessionWithTurns swt = findLocked(sessionId);
            if (swt == null || closed) return swt == null ? null : swt.session;
            swt.session = new Session(swt.session.id(), truncate(title.trim(), 40),
                    swt.session.createdTime(), now(), swt.turns.size(), true);
            snapshot = snapshotLocked();
            save();
            return swt.session;
        }
    }

    /** AI 自动标题：仅当标题尚未定型时生效；成功后同样定型。 */
    public Session autoTitleSession(String sessionId, String title) {
        if (sessionId == null || title == null || title.isBlank()) return null;
        synchronized (lock) {
            ensureLoadedLocked();
            SessionWithTurns swt = findLocked(sessionId);
            if (swt == null || closed || swt.session.titleLocked()) {
                return swt == null ? null : swt.session;
            }
            swt.session = new Session(swt.session.id(), truncate(title.trim(), 40),
                    swt.session.createdTime(), now(), swt.turns.size(), true);
            snapshot = snapshotLocked();
            save();
            return swt.session;
        }
    }

    /** 追加一轮（在后台线程调用）。会话不存在时自动创建。返回最新列表。 */
    public List<Session> addTurn(String sessionId, String title,
                                 String method, String url, String prompt, String result) {
        Turn turn = new Turn(System.currentTimeMillis(), method, url,
                truncate(prompt, 8_000), truncate(result, MAX_RESULT_CHARS));
        synchronized (lock) {
            ensureLoadedLocked();
            if (closed) return snapshot;
            SessionWithTurns target = findLocked(sessionId);
            if (target == null) {
                target = new SessionWithTurns(new Session(sessionId,
                        truncate(title == null || title.isBlank() ? "新会话" : title, 40),
                        now(), now(), 0, false), new ArrayList<>());
                data.add(target);
            }
            target.turns.add(turn);
            while (target.turns.size() > MAX_TURNS_PER_SESSION) {
                target.turns.remove(0);
            }
            String newTitle = target.session.titleLocked() || title == null || title.isBlank()
                    ? target.session.title() : truncate(title, 40);
            target.session = new Session(target.session.id(), newTitle,
                    target.session.createdTime(), now(), target.turns.size(), target.session.titleLocked());
            trimLocked(sessionId);
            List<Session> latest = snapshotLocked();
            snapshot = latest;
            save();
            return latest;
        }
    }

    /** 读取某个会话的完整轮次（回放用）。 */
    public SessionDetail detail(String sessionId) {
        synchronized (lock) {
            ensureLoadedLocked();
            SessionWithTurns swt = findLocked(sessionId);
            return swt == null ? null : new SessionDetail(swt.session, List.copyOf(swt.turns));
        }
    }

    /** 删除会话。 */
    public void deleteSession(String sessionId) {
        synchronized (lock) {
            ensureLoadedLocked();
            if (closed) return;
            protectedSessionIds.remove(sessionId);
            if (data.removeIf(swt -> swt.session.id().equals(sessionId))) {
                snapshot = snapshotLocked();
                save();
            }
        }
    }

    /** 最新在前的不可变快照。首次调用会读盘（小文件），之后只读快照。 */
    public List<Session> list() {
        if (!loaded) {
            synchronized (lock) {
                ensureLoadedLocked();
            }
        }
        return snapshot;
    }

    public void clear() {
        synchronized (lock) {
            ensureLoadedLocked();
            if (closed) return;
            data.clear();
            snapshot = List.of();
            save();
        }
    }

    // ================= 内部 =================

    /** 落盘结构：session 元数据 + 轮次。 */
    private static final class SessionWithTurns {
        Session session;
        List<Turn> turns = new ArrayList<>();

        SessionWithTurns() {
        }

        SessionWithTurns(Session session, List<Turn> turns) {
            this.session = session;
            this.turns = turns;
        }
    }

    private SessionWithTurns findLocked(String sessionId) {
        if (sessionId == null) return null;
        for (SessionWithTurns swt : data) {
            if (swt.session != null && sessionId.equals(swt.session.id())) return swt;
        }
        return null;
    }

    /** 超出上限时按 lastTime 删最旧的；不删受保护会话与刚写入的会话。 */
    private void trimLocked(String justTouched) {
        while (data.size() > MAX_SESSIONS) {
            SessionWithTurns victim = data.stream()
                    .filter(s -> !protectedSessionIds.contains(s.session.id())
                            && !s.session.id().equals(justTouched))
                    .min(Comparator.comparing((SessionWithTurns s) -> nullToEmpty(s.session.lastTime())))
                    .orElse(null);
            if (victim == null) break;
            data.remove(victim);
        }
    }

    private List<Session> snapshotLocked() {
        List<Session> copy = new ArrayList<>();
        for (int i = data.size() - 1; i >= 0; i--) {
            copy.add(data.get(i).session);
        }
        // 最近活跃在前；lastTime 相同时后创建的在前（稳定排序保持反转后的顺序）
        copy.sort(Comparator.comparing((Session s) -> nullToEmpty(s.lastTime())).reversed());
        return java.util.Collections.unmodifiableList(copy);
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private static String now() {
        return LocalDateTime.now().format(TS);
    }

    private Path file() {
        return baseDir == null ? null : baseDir.resolve("analysis-runs").resolve("sessions.json");
    }

    private Path legacyFile() {
        return baseDir == null ? null : baseDir.resolve("analysis-runs").resolve("analysis-runs.json");
    }

    private void ensureLoadedLocked() {
        if (loaded) return;
        loaded = true;
        data.clear();
        data.addAll(load());
        snapshot = snapshotLocked();
    }

    private List<SessionWithTurns> load() {
        Path f = file();
        if (f == null) return new ArrayList<>();
        if (Files.isRegularFile(f)) {
            try {
                List<SessionWithTurns> loadedList = JsonFiles.read(f, LIST_TYPE);
                List<SessionWithTurns> out = new ArrayList<>();
                for (SessionWithTurns swt : loadedList) {
                    if (swt == null || swt.session == null || swt.session.id() == null) continue;
                    if (swt.turns == null) swt.turns = new ArrayList<>();
                    out.add(swt);
                }
                return out;
            } catch (IOException e) {
                // 损坏：隔离保留，不当空表覆盖
                com.ai.analyzer.util.AppLogBuffer.error("SessionStore", "会话文件损坏，已隔离: " + e.getMessage());
                JsonFiles.quarantine(f);
                return new ArrayList<>();
            }
        }
        // 首次（无 sessions.json）：迁移旧 analysis-runs.json；先落盘新文件，成功后才改名旧文件
        List<SessionWithTurns> migrated = migrateLegacy();
        if (migrated == null) return new ArrayList<>();
        if (closed) return migrated;
        try {
            JsonFiles.write(f, migrated);
            Path legacy = legacyFile();
            Files.move(legacy, legacy.resolveSibling("analysis-runs.json.bak"),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            com.ai.analyzer.util.AppLogBuffer.error("SessionStore", "旧历史迁移落盘失败（旧文件保留）: " + e.getMessage());
        }
        return migrated;
    }

    /** 旧 run 历史迁移：相邻间隔 < 60min 的 run 归为同一会话。无旧文件或解析失败返回 null。 */
    private List<SessionWithTurns> migrateLegacy() {
        Path legacy = legacyFile();
        if (legacy == null || !Files.isRegularFile(legacy)) return null;
        try {
            List<AnalysisRunStore.Run> runs = JsonFiles.read(legacy, LEGACY_TYPE);
            List<SessionWithTurns> out = new ArrayList<>();
            SessionWithTurns current = null;
            long lastTime = -1;
            int groupSeq = 0;
            for (AnalysisRunStore.Run run : runs) {
                if (run == null) continue;
                long t = run.id();
                String time = run.time() != null ? run.time() : now();
                if (current == null || t - lastTime > LEGACY_GROUP_GAP_MS) {
                    groupSeq++;
                    current = new SessionWithTurns(new Session(
                            "legacy-" + groupSeq + "-" + t, titleOf(run), time, time, 0), new ArrayList<>());
                    out.add(current);
                }
                current.turns.add(new Turn(t, run.method(), run.url(), run.prompt(), run.result()));
                current.session = new Session(current.session.id(), current.session.title(),
                        current.session.createdTime(), time, current.turns.size());
                lastTime = t;
            }
            return out;
        } catch (IOException e) {
            // 旧文件解析失败：保持原样，不迁移也不改名
            return null;
        }
    }

    private static String titleOf(AnalysisRunStore.Run run) {
        String target = run.url() == null ? "" : run.url();
        if (target.length() > 34) target = target.substring(0, 33) + "…";
        String prompt = run.prompt() == null ? "" : run.prompt().trim();
        if (!prompt.isEmpty()) {
            String first = prompt.replaceAll("\\s+", " ");
            if (first.length() > 30) first = first.substring(0, 29) + "…";
            return (run.method() == null ? "" : run.method() + " ") + target + " · " + first;
        }
        return (run.method() == null ? "" : run.method() + " ") + (target.isEmpty() ? "自由对话" : target);
    }

    private void save() {
        Path f = file();
        if (f == null || closed) return;
        try {
            JsonFiles.write(f, data);
        } catch (IOException e) {
            com.ai.analyzer.util.AppLogBuffer.error("SessionStore", "保存会话失败: " + e.getMessage());
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "\n…[已截断]";
    }
}
