package com.ai.analyzer.project;

import com.ai.analyzer.core.AgentDigestStore;
import com.ai.analyzer.core.AgentRole;
import com.ai.analyzer.core.SessionStore;
import com.ai.analyzer.graph.GraphStore;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * 一个已打开的项目：会话、资产图谱、agent 状态目录的唯一入口。
 * <p>
 * <b>使用规则：任务开始时取一次并一直用同一个引用</b>（流量入队、分析、整理轮、UI 弹窗都是）。
 * 切换项目不会关闭旧的 context，因此迟到的写入仍落在原项目；项目被删除后 context 进入关闭状态，写入被丢弃。
 */
public final class ProjectContext {

    private final String id;
    private final Path dataDir;
    private final Path agentWorkspace;
    private final Path stateFile;
    private final Consumer<String> errorLog;
    private final GraphStore graph;
    private final SessionStore sessions;
    private final AgentDigestStore digests = new AgentDigestStore();

    private volatile Project project;
    private volatile boolean closed;
    private Map<String, String> state;

    /**
     * @param dataDir        会话/图谱/收尾产物所在目录；默认项目即工作区根，因此旧数据原地可用
     * @param agentWorkspace agent 的文件工作区；默认项目且未配置工作区时为 null（沿用 Harness 的默认位置）
     * @param metaDir        {@code <root>/projects/<id>}
     */
    ProjectContext(Project project, Path dataDir, Path agentWorkspace, Path metaDir, Consumer<String> errorLog) {
        this.id = project.id();
        this.project = project;
        this.dataDir = dataDir;
        this.agentWorkspace = agentWorkspace;
        this.stateFile = metaDir.resolve("state.json");
        this.errorLog = errorLog;
        this.graph = new GraphStore(dataDir);
        this.sessions = new SessionStore(dataDir);
    }

    public String id() { return id; }

    /** 最新元数据（名称、范围等可能被编辑）。 */
    public Project project() { return project; }

    public boolean isDefault() { return Project.DEFAULT_ID.equals(id); }

    public Path dataDir() { return dataDir; }

    /** 传给 AgentScopeAgentRuntime.workspacePath 的目录，可能为 null。 */
    public Path agentWorkspace() { return agentWorkspace; }

    /** 超长 HTTP 报文的落盘目录。 */
    public Path cacheDir() { return dataDir.resolve(".cache"); }

    /** 整理报告/POC 的基准目录。 */
    public Path artifactsDir() { return dataDir; }

    /**
     * AgentScope 会话状态（模型上下文）目录；默认项目返回 null，沿用 {@code ~/.agentscope/state}，旧会话可续聊。
     * 不能放进 {@code .agents/<role>}：重置会话会整目录删除。
     */
    public Path agentStateHome() { return isDefault() ? null : dataDir.resolve(".agent-state"); }

    /** 侧栏聊天记录文件；默认项目返回 null，沿用原来的全局文件。 */
    public Path chatHistoryFile() { return isDefault() ? null : dataDir.resolve("chat-history.dat"); }

    public GraphStore graph() { return graph; }

    public SessionStore sessions() { return sessions; }

    public AgentDigestStore digests() { return digests; }

    public boolean isClosed() { return closed; }

    /** 该角色上次使用的会话 id；没有则返回 null。AgentScope 按 id 落盘上下文，记住它才能在重启后续聊。 */
    public synchronized String lastSessionId(AgentRole role) {
        return loadState().get(role.name());
    }

    public synchronized void setLastSessionId(AgentRole role, String sessionId) {
        if (closed) return;
        Map<String, String> s = loadState();
        if (java.util.Objects.equals(s.get(role.name()), sessionId)) return;
        if (sessionId == null) s.remove(role.name());
        else s.put(role.name(), sessionId);
        try {
            JsonFiles.write(stateFile, s);
        } catch (IOException e) {
            errorLog.accept("保存项目状态失败: " + e.getMessage());
        }
    }

    private Map<String, String> loadState() {
        if (state != null) return state;
        state = new TreeMap<>();
        if (Files.isRegularFile(stateFile)) {
            try {
                Map<?, ?> raw = JsonFiles.read(stateFile, Map.class);
                raw.forEach((k, v) -> {
                    if (k != null && v instanceof String s) state.put(k.toString(), s);
                });
            } catch (IOException e) {
                errorLog.accept("项目状态损坏，已隔离: " + e.getMessage());
                JsonFiles.quarantine(stateFile);
            }
        }
        return state;
    }

    void update(Project p) {
        this.project = p;
    }

    /** 之后的写入全部丢弃，绝不重建文件（目录可能已移入回收站）。 */
    synchronized void close() {
        if (closed) return;
        closed = true;
        sessions.close();
        graph.close();
    }

    @Override
    public String toString() {
        return project.name();
    }
}
