package com.ai.analyzer.project;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * 项目的增删改与切换。
 *
 * <pre>
 * 工作区根/
 *   knowledge-graph.db、analysis-runs/ ...   默认项目的数据（即升级前的原有数据，不搬迁）
 *   projects/last-project.json
 *   projects/default/project.json, state.json
 *   projects/&lt;id&gt;/project.json, state.json  以及该项目的图谱、会话、agent 状态
 *   projects/.trash/                         删除的项目，可手工恢复
 * </pre>
 *
 * 监听器在调用线程上同步触发且不持锁；Swing 监听器需自行 invokeLater。
 */
public final class ProjectManager implements AutoCloseable {

    private static final String ID_PATTERN = "[a-z0-9][a-z0-9-]{0,63}";

    public enum Change {
        /** 项目增删改（不含切换）。 */
        PROJECTS,
        /** 当前项目已切换（包括工作区根变化）。 */
        SWITCHED
    }

    private record LastProject(String projectId) {
    }

    private final Consumer<String> errorLog;
    private final Object lock = new Object();
    private final List<Consumer<Change>> listeners = new CopyOnWriteArrayList<>();
    private final Map<String, Project> projects = new ConcurrentHashMap<>();
    private final Map<String, ProjectContext> contexts = new ConcurrentHashMap<>();

    private Path configuredRoot;
    private Path root;
    private volatile ProjectContext current;
    private volatile boolean closed;

    /** 未配置工作区时的回落位置，与历史行为一致。 */
    public static Path fallbackRoot() {
        return Path.of(System.getProperty("user.home", "."), "ai-analyzer-workplace");
    }

    /** @param workplaceRoot 配置的工作区根；null 表示未配置 */
    public ProjectManager(Path workplaceRoot, Consumer<String> errorLog) {
        this.errorLog = errorLog == null ? s -> { } : errorLog;
        synchronized (lock) {
            open(workplaceRoot);
        }
    }

    /**
     * 更换工作区根：关闭旧根下的全部项目，载入新根。相同路径不做任何事。
     *
     * @return true 表示发生了变化（已触发 SWITCHED）
     */
    public boolean setRoot(Path workplaceRoot) {
        List<ProjectContext> old;
        synchronized (lock) {
            if (closed) return false;
            Path next = normalize(workplaceRoot);
            if (java.util.Objects.equals(next, configuredRoot)) return false;
            old = List.copyOf(contexts.values());
            open(workplaceRoot);
        }
        // 先切到新根再关旧库：监听方取到的 current 始终可用
        fire(Change.SWITCHED);
        old.forEach(ProjectContext::close);
        return true;
    }

    /** 配置的工作区根；未配置时为 null。 */
    public Path configuredRoot() {
        synchronized (lock) {
            return configuredRoot;
        }
    }

    // ========== 查询（无锁，可在代理线程与 EDT 调用） ==========

    public ProjectContext current() {
        return current;
    }

    public Project get(String projectId) {
        return projectId == null ? null : projects.get(projectId);
    }

    /** 默认项目在最前，其余按创建时间排序。 */
    public List<Project> list() {
        List<Project> out = new ArrayList<>(projects.values());
        out.sort(Comparator.comparing((Project p) -> !p.isDefault())
                .thenComparingLong(Project::createdAt).thenComparing(Project::id));
        return out;
    }

    // ========== 变更 ==========

    /** 新建项目，不切换。 */
    public Project create(String name, String description, List<String> scope) throws IOException {
        requireName(name);
        Project p;
        synchronized (lock) {
            requireUniqueName(name, null);
            long now = System.currentTimeMillis();
            p = new Project(newId(), name, description, scope, now, now);
            save(p);
            projects.put(p.id(), p);
        }
        fire(Change.PROJECTS);
        return p;
    }

    public Project update(String projectId, String name, String description, List<String> scope) throws IOException {
        requireName(name);
        Project p;
        synchronized (lock) {
            Project old = require(projectId);
            requireUniqueName(name, projectId);
            p = new Project(old.id(), name, description, scope, old.createdAt(), System.currentTimeMillis());
            save(p);
            projects.put(p.id(), p);
            ProjectContext ctx = contexts.get(projectId);
            if (ctx != null) ctx.update(p);
        }
        fire(Change.PROJECTS);
        return p;
    }

    /**
     * 切换当前项目。只换引用，不关闭旧项目：仍在跑的任务会写回各自的项目。
     * 调用方负责在切换前后中断/重绑前台 agent。
     */
    public ProjectContext switchTo(String projectId) {
        ProjectContext ctx;
        synchronized (lock) {
            require(projectId);
            if (current.id().equals(projectId)) return current;
            ctx = activate(projectId);
            rememberLast(projectId);
        }
        fire(Change.SWITCHED);
        return ctx;
    }

    /**
     * 删除项目（目录移入 .trash）。默认项目与当前项目不可删除：当前项目要先切走，
     * 以便调用方完成前台 agent 的收尾。失败时项目保留。
     */
    public void delete(String projectId) throws IOException {
        synchronized (lock) {
            Project p = require(projectId);
            if (p.isDefault()) throw new IllegalArgumentException("默认项目不能删除");
            if (current.id().equals(projectId)) throw new IllegalArgumentException("请先切换到其他项目再删除");
            ProjectContext ctx = contexts.remove(projectId);
            if (ctx != null) ctx.close(); // 释放 SQLite 句柄，否则 Windows 下无法移动
            Path dir = metaDir(projectId);
            if (Files.exists(dir)) {
                Path trash = root.resolve("projects").resolve(".trash");
                Files.createDirectories(trash);
                Files.move(dir, trash.resolve(projectId + "-" + System.currentTimeMillis()));
            }
            projects.remove(projectId);
        }
        fire(Change.PROJECTS);
    }

    public Path dataDir(String projectId) {
        synchronized (lock) {
            return require(projectId).isDefault() ? root : metaDir(projectId);
        }
    }

    public void addListener(Consumer<Change> listener) {
        listeners.add(listener);
    }

    public void removeListener(Consumer<Change> listener) {
        listeners.remove(listener);
    }

    @Override
    public void close() {
        synchronized (lock) {
            if (closed) return;
            closed = true;
            listeners.clear();
            contexts.values().forEach(ProjectContext::close);
        }
    }

    // ========== 内部 ==========

    private void open(Path workplaceRoot) {
        configuredRoot = normalize(workplaceRoot);
        root = configuredRoot != null ? configuredRoot : fallbackRoot().toAbsolutePath().normalize();
        contexts.clear();
        projects.clear();
        long now = System.currentTimeMillis();
        loadProjects();
        // 默认项目只有被编辑过才有 project.json，不在用户目录里凭空写文件
        projects.computeIfAbsent(Project.DEFAULT_ID, id -> new Project(id, "默认项目", "", List.of(), now, now));
        activate(readLast());
    }

    private ProjectContext activate(String projectId) {
        ProjectContext ctx = contexts.computeIfAbsent(projectId, id -> {
            Project p = projects.get(id);
            Path meta = metaDir(id);
            return p.isDefault()
                    ? new ProjectContext(p, root, configuredRoot, meta, errorLog)
                    : new ProjectContext(p, meta, meta, meta, errorLog);
        });
        current = ctx;
        return ctx;
    }

    private void loadProjects() {
        Path dir = root.resolve("projects");
        if (!Files.isDirectory(dir)) return;
        try (var dirs = Files.list(dir)) {
            for (Path d : dirs.filter(Files::isDirectory).toList()) {
                String id = d.getFileName().toString();
                Path file = d.resolve("project.json");
                if (!id.matches(ID_PATTERN) || !Files.isRegularFile(file)) continue;
                try {
                    Project p = JsonFiles.read(file, Project.class);
                    // 以目录名为准，避免手工复制目录后 id 冲突
                    projects.put(id, new Project(id, p.name(), p.description(), p.scope(), p.createdAt(), p.updatedAt()));
                } catch (IOException e) {
                    errorLog.accept("跳过损坏的项目 " + id + ": " + e.getMessage());
                }
            }
        } catch (IOException e) {
            errorLog.accept("读取项目目录失败: " + e.getMessage());
        }
    }

    private String readLast() {
        Path file = lastFile();
        if (Files.isRegularFile(file)) {
            try {
                String id = JsonFiles.<LastProject>read(file, LastProject.class).projectId();
                if (id != null && projects.containsKey(id)) return id;
            } catch (IOException e) {
                errorLog.accept("读取上次项目失败: " + e.getMessage());
            }
        }
        return Project.DEFAULT_ID;
    }

    private void rememberLast(String projectId) {
        try {
            JsonFiles.write(lastFile(), new LastProject(projectId));
        } catch (IOException e) {
            errorLog.accept("记录当前项目失败: " + e.getMessage());
        }
    }

    private void save(Project p) throws IOException {
        JsonFiles.write(metaDir(p.id()).resolve("project.json"), p);
    }

    private Path lastFile() {
        return root.resolve("projects").resolve("last-project.json");
    }

    private Path metaDir(String projectId) {
        return root.resolve("projects").resolve(projectId);
    }

    private Project require(String id) {
        Project p = get(id);
        if (p == null) throw new IllegalArgumentException("项目不存在: " + id);
        return p;
    }

    private void requireUniqueName(String name, String exceptId) {
        for (Project p : projects.values()) {
            if (!p.id().equals(exceptId) && p.name().equalsIgnoreCase(name.trim())) {
                throw new IllegalArgumentException("已存在同名项目: " + name.trim());
            }
        }
    }

    private static void requireName(String name) {
        if (name == null || name.isBlank()) throw new IllegalArgumentException("项目名称不能为空");
    }

    private static Path normalize(Path p) {
        return p == null || p.toString().isBlank() ? null : p.toAbsolutePath().normalize();
    }

    private static String newId() {
        return UUID.randomUUID().toString().substring(0, 13);
    }

    private void fire(Change change) {
        for (Consumer<Change> l : listeners) {
            try {
                l.accept(change);
            } catch (RuntimeException e) {
                errorLog.accept("项目监听器异常: " + e.getMessage());
            }
        }
    }
}
