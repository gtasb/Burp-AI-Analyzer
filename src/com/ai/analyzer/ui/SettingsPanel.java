package com.ai.analyzer.ui;

import burp.api.montoya.MontoyaApi;
import com.ai.analyzer.core.AgentApiClient;
import com.ai.analyzer.core.PluginSettings;
import com.ai.analyzer.scan.pscan.PassiveScanApiClient;
import com.ai.analyzer.scan.pscan.PassiveScanManager;
import com.ai.analyzer.scan.pscan.PassiveScanTask;
import com.ai.analyzer.agent.skills.Skill;
import com.ai.analyzer.agent.skills.SkillManager;
import com.ai.analyzer.scan.rulesmatch.PreScanFilterManager;
import com.ai.analyzer.ui.active.ActiveAnalysisPanel;
import com.ai.analyzer.core.ModelListFetcher;

import javax.swing.*;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.event.ListSelectionEvent;
import javax.swing.table.DefaultTableModel;
import javax.swing.table.TableCellRenderer;
import javax.swing.text.JTextComponent;
import java.awt.*;
import java.io.File;
import java.io.FileOutputStream;
import java.io.ObjectOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class SettingsPanel {
    private final MontoyaApi api;
    private final AgentApiClient apiClient;
    /** 侧栏聊天 agent（与主动分析拆分后需要同步同一份配置） */
    private AgentApiClient sidebarApiClient;
    /** 证据整理 agent（独立上下文，同一份 API 配置） */
    private AgentApiClient organizerApiClient;
    private final PreScanFilterManager preScanFilterManager;
    private PassiveScanManager passiveScanManager;
    private ActiveAnalysisPanel activeAnalysisPanel;
    private final SettingsHost host;

    // UI组件
    private JComboBox<String> apiProviderComboBox; // API 提供者下拉框
    private JTextField apiUrlField;
    private JTextField apiKeyField;
    private String currentApiKeySecret = "";
    private JComboBox<String> modelComboBox;
    /** 模型下拉数据源 */
    private final DefaultComboBoxModel<String> modelComboModel = new DefaultComboBoxModel<>();
    /** “获取模型”状态提示 */
    private JLabel modelLoadingLabel;
    private JTextField customParametersField; // 自定义参数输入框
    private JTextField maxTokensField; // 显式上下文预算输入框
    private JComboBox<String> thinkingEffortComboBox; // 模型思考强度
    private boolean updatingEffortCombo; // 重建档位下拉时抑制 action（避免把选中值写回客户端）
    private JLabel thinkingEffortHintLabel; // 模型列表接口返回的思考强度能力提示
    private final Map<String, ModelListFetcher.ModelEntry> modelEntriesById = new HashMap<>();
    private JTextField tokenBudgetField; // 扫描周期 Token 预算
    private JTextField activeMaxItersField; // 主动分析 ReAct 单轮上限
    private JTextField passiveMaxItersField; // 被动扫描 ReAct 单轮上限输入框
    private JComboBox<String> apiProfileComboBox;
    private final List<PluginSettings.ApiProfile> apiProfiles = new ArrayList<>();
    private JCheckBox enableSearchCheckBox;
    private JCheckBox enableMcpCheckBox;
    private JCheckBox enableBurpMcpSendToolsCheckBox;
    private JTextField BurpMcpUrlField;
    private JTextField burpMcpAuthorizationField;
    private JCheckBox enableRagMcpCheckBox;
    private JTextField ragMcpDocumentsPathField;
    private JTextField workplaceDirectoryField;
    private JCheckBox enableFileSystemAccessCheckBox;
    private JCheckBox enableChromeMcpCheckBox;
    private JTextField chromeMcpUrlField;

    // 前置扫描器组件
    private JCheckBox enablePreScanCheckbox;
    // CLI 标签页组件
    private JCheckBox enableCliToolCheckBox;
    private JCheckBox enableFileSystemSandboxCheckBox;
    private JLabel sandboxStateLabel;
    private JTextArea cliWhitelistArea;
    private JTextArea cliToolPromptArea;
    private JButton browseWorkplaceDirButton;

    // Skills 组件
    private SkillManager skillManager;
    private JCheckBox enableSkillsCheckBox;
    private JTextField skillsDirectoryField;
    private JTable skillsTable;
    private DefaultTableModel skillsTableModel;
    private JTextArea skillPreviewPane;
    private JButton refreshSkillsButton;
    private JButton createExampleSkillButton;

    // 自定义系统提示词 & 被动扫描过滤
    private JTextArea activeSystemPromptArea;
    private JTextArea passiveSystemPromptArea;
    private JTextArea passiveScanSkipExtensionsArea;
    private JTextArea passiveScanDomainBlacklistArea;
    private JTextArea passiveScanDomainWhitelistArea;

    // 联网搜索配置
    private JComboBox<String> searchModeComboBox;
    private JTextField tavilyApiKeyField;
    private JTextField tavilyBaseUrlField;
    private JTextField googleApiKeyField;
    private JTextField googleCsiField;

    // 自定义 MCP 配置
    private JTextArea customMcpConfigArea;
    private JLabel customMcpStatusLabel;
    private JCheckBox enableCustomMcpCheckBox;
    private JLabel customMcpSummaryLabel;

    private JButton saveSettingsButton;
    private JButton loadSettingsButton;
    private JCheckBox organizerAutoContinueCheckBox;
    private JSpinner organizerRoundsSpinner;

    public interface SettingsHost {
        ActiveAnalysisPanel getActiveAnalysisPanel();
        void onSettingsApplied();
        void flashStatusMessage(String message);
        void setPromptTextForAllModes(String text);
        String getUserPromptText();
        /** 设置加载后刷新「请求分析」页的被动扫描流量来源勾选。 */
        void refreshPassiveScanSources();
        /** 工作区根已确认变更（失焦/回车/浏览/加载设置），由宿主切换项目根并重绑各 agent。 */
        default void onWorkplaceRootChanged(String workplaceRoot) { }
        /** 缓存页统计/清理的目标目录：当前项目的数据目录。 */
        default String currentProjectDataDir() { return null; }
        /** 释放当前项目图谱库的文件句柄（Windows 下否则删不掉）。 */
        default void releaseCurrentGraphFile() { }
        /** 当前项目的侧栏聊天记录文件；null 表示沿用全局文件。 */
        default java.nio.file.Path currentChatHistoryFile() { return null; }
        /** 绑定到"此刻的当前项目"的图谱句柄释放器：清理在后台执行，期间可能已切换项目。 */
        default Runnable graphFileReleaserForCurrentProject() { return this::releaseCurrentGraphFile; }
        /** 当前项目的 AgentScope 状态目录；默认项目为 null（在 ~/.agentscope/state）。 */
        default java.nio.file.Path currentAgentStateHome() { return null; }
        default String currentProjectName() { return null; }
        /** 对「主动分析」各个会话面板执行操作（默认只看当前选中的面板）。 */
        default void forEachActivePanel(java.util.function.Consumer<ActiveAnalysisPanel> action) {
            ActiveAnalysisPanel p = getActiveAnalysisPanel();
            if (p != null) action.accept(p);
        }
        /** 多会话并行时所有打开会话的 agent 客户端（配置快照扇出/预热）。 */
        default java.util.List<AgentApiClient> extraAgentClients() { return java.util.List.of(); }
        /** 「清理 Agent 记忆」后重建所有会话运行时（上下文清空，界面轮次保留）。 */
        default void reloadSessionsAfterPurge() { }
    }

    public SettingsPanel(MontoyaApi api, AgentApiClient apiClient,
            PreScanFilterManager preScanFilterManager,
            PassiveScanManager passiveScanManager,
            ActiveAnalysisPanel activeAnalysisPanel,
            SettingsHost host) {
        this.api = api;
        this.apiClient = apiClient;
        this.preScanFilterManager = preScanFilterManager;
        this.passiveScanManager = passiveScanManager;
        this.activeAnalysisPanel = activeAnalysisPanel;
        this.host = host;
    }

    public void addTabsTo(JTabbedPane tabbedPane) {
        tabbedPane.addTab("配置", createConfigTabPanel());
        tabbedPane.addTab("Cli", createCliTabPanel());
        JPanel skillsPanel = createSkillsTabPanel();
        tabbedPane.addTab("技能", skillsPanel);
        tabbedPane.addTab("缓存", createCacheTabPanel());
    }

    // ======================== 缓存管理 ========================

    private enum CacheKind {
        HTTP_DUMPS("HTTP 报文缓存", "工作区 .cache/ 下由超长报文落盘产生的文件"),
        TOOL_RESULTS("大工具结果", "工具输出超过 16KB 时自动落盘的 large_tool_results/"),
        AGENT_MEMORY("Agent 会话与记忆", "agent 的 MEMORY.md、memory/ 与会话状态（等同新会话）"),
        ANALYSIS_RUNS("主动分析历史", "工作区 analysis-runs/ 下的 run 历史（清空后历史下拉框为空）"),
        ORGANIZER_ARTIFACTS("渗透报告与POC", "工作区 reports/ 与 pocs/（整理 agent 产出的报告与复测脚本）"),
        GRAPH("资产图谱数据", "knowledge-graph.db 及 WAL 文件（不可恢复，等同重置图谱与笔记）"),
        PYTHON_WORKDIR("Python 工作目录", "agent 生成并复用的 python-workdir/ 脚本"),
        CHAT_HISTORY("聊天历史", "~/.burp_ai_chat_history.dat（侧栏对话记录，删除不可恢复）"),
        RUNTIME_LOGS("运行时日志与统计", "Logger/Debug 内存日志与 Token 统计（仅内存）");

        final String title;
        final String description;

        CacheKind(String title, String description) {
            this.title = title;
            this.description = description;
        }
    }

    private record CacheRow(CacheKind kind, JCheckBox box, JLabel sizeLabel) {
    }

    private JPanel createCacheTabPanel() {
        JPanel panel = new JPanel(new BorderLayout(8, 8));
        panel.setBorder(javax.swing.BorderFactory.createEmptyBorder(10, 10, 10, 10));

        JLabel pathLabel = new JLabel();
        pathLabel.setFont(pathLabel.getFont().deriveFont(Font.PLAIN, 12f));
        JLabel noteLabel = new JLabel("清理不可恢复；清理资产图谱建议先停止扫描。收藏列表不在本页清理。");
        noteLabel.setForeground(Color.GRAY);
        noteLabel.setFont(noteLabel.getFont().deriveFont(Font.PLAIN, 11f));

        JButton refreshButton = new JButton("刷新大小");
        JPanel topText = new JPanel(new java.awt.GridLayout(0, 1, 0, 2));
        topText.add(pathLabel);
        topText.add(noteLabel);
        JPanel top = new JPanel(new BorderLayout(8, 4));
        top.add(topText, BorderLayout.CENTER);
        JPanel refreshWrap = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        refreshWrap.add(refreshButton);
        top.add(refreshWrap, BorderLayout.EAST);

        JPanel listPanel = new JPanel();
        listPanel.setLayout(new BoxLayout(listPanel, BoxLayout.Y_AXIS));
        List<CacheRow> rows = new ArrayList<>();
        for (CacheKind kind : CacheKind.values()) {
            JPanel row = new JPanel(new BorderLayout(8, 0));
            row.setBorder(javax.swing.BorderFactory.createCompoundBorder(
                    javax.swing.BorderFactory.createMatteBorder(0, 0, 1, 0, new Color(230, 232, 236)),
                    javax.swing.BorderFactory.createEmptyBorder(8, 4, 8, 4)));
            JCheckBox box = new JCheckBox(kind.title);
            box.setFont(box.getFont().deriveFont(Font.BOLD, 12f));
            JLabel desc = new JLabel(kind.description);
            desc.setForeground(Color.GRAY);
            desc.setFont(desc.getFont().deriveFont(Font.PLAIN, 11f));
            JPanel text = new JPanel(new java.awt.GridLayout(0, 1, 0, 2));
            text.add(box);
            text.add(desc);
            JLabel size = new JLabel("-");
            size.setFont(size.getFont().deriveFont(Font.PLAIN, 12f));
            row.add(text, BorderLayout.CENTER);
            row.add(size, BorderLayout.EAST);
            listPanel.add(row);
            rows.add(new CacheRow(kind, box, size));
        }

        JScrollPane scroll = new JScrollPane(listPanel);
        scroll.setBorder(javax.swing.BorderFactory.createEmptyBorder());

        JButton selectAllButton = new JButton("全选");
        selectAllButton.addActionListener(e -> {
            for (CacheRow row : rows) row.box().setSelected(true);
        });
        JButton clearButton = new JButton("清理选中缓存");
        JLabel statusLabel = new JLabel(" ");
        JPanel bottom = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));
        bottom.add(selectAllButton);
        bottom.add(clearButton);
        bottom.add(statusLabel);

        panel.add(top, BorderLayout.NORTH);
        panel.add(scroll, BorderLayout.CENTER);
        panel.add(bottom, BorderLayout.SOUTH);

        Runnable refresh = () -> refreshCacheSizes(rows, pathLabel, statusLabel);
        cacheRefresh = refresh;
        refreshButton.addActionListener(e -> refresh.run());
        clearButton.addActionListener(e -> clearSelectedCaches(rows, statusLabel, refresh));

        // 首次打开时延后计算，避免构造阶段阻塞 EDT；之后每次切到本页/切换项目/保存设置都重算，
        // 避免显示构造时（工作区根尚未从设置加载、仍是回落目录）的过期路径与 0 字节统计
        panel.addHierarchyListener(e -> {
            if ((e.getChangeFlags() & java.awt.event.HierarchyEvent.SHOWING_CHANGED) != 0
                    && panel.isShowing()) {
                refresh.run();
            }
        });
        SwingUtilities.invokeLater(refresh);
        return panel;
    }

    /** 供宿主在切换项目/保存设置后触发缓存页重新统计（EDT）。 */
    public void refreshCachePanel() {
        Runnable r = cacheRefresh;
        if (r != null) {
            if (SwingUtilities.isEventDispatchThread()) r.run();
            else SwingUtilities.invokeLater(r);
        }
    }

    /** 缓存页刷新动作（标签页创建后赋值）。 */
    private Runnable cacheRefresh;

    private String cacheBaseDir() {
        String projectDir = host != null ? host.currentProjectDataDir() : null;
        return projectDir != null ? projectDir : getWorkplaceDirectoryPath();
    }

    /** 解析某种缓存在当前配置下对应的路径（工作区可能为空）。 */
    private List<java.nio.file.Path> cachePaths(CacheKind kind, String workplace) {
        List<java.nio.file.Path> paths = new ArrayList<>();
        java.nio.file.Path ws = null;
        if (workplace != null && !workplace.isEmpty()) {
            try {
                ws = java.nio.file.Path.of(workplace).toAbsolutePath().normalize();
            } catch (Exception ignored) {
            }
        }
        String user = System.getProperty("user.name", "burp-user");
        switch (kind) {
            case HTTP_DUMPS -> {
                if (ws != null) paths.add(ws.resolve(".cache"));
            }
            case TOOL_RESULTS -> {
                if (ws != null) {
                    paths.add(ws.resolve("large_tool_results"));
                    paths.add(ws.resolve(user).resolve("large_tool_results"));
                }
            }
            case AGENT_MEMORY -> {
                if (ws != null) {
                    paths.add(ws.resolve(user).resolve("MEMORY.md"));
                    paths.add(ws.resolve(user).resolve("memory"));
                    // 拆分后的角色状态目录 + 历史遗留目录
                    paths.add(ws.resolve(".agents"));
                    paths.add(ws.resolve("agents").resolve("burp-ai-analyzer"));
                    paths.add(ws.resolve("agents").resolve("burp-ai-active"));
                    paths.add(ws.resolve("agents").resolve("burp-ai-sidebar"));
                    paths.add(ws.resolve("agents").resolve("burp-ai-organizer"));
                    // 非默认项目的模型上下文（AgentScope 状态库）在项目目录里
                    java.nio.file.Path stateHome = host != null ? host.currentAgentStateHome() : null;
                    if (stateHome != null) paths.add(stateHome);
                }
            }
            case ANALYSIS_RUNS -> {
                java.nio.file.Path base = ws != null
                        ? ws
                        : java.nio.file.Path.of(System.getProperty("user.home"), "ai-analyzer-workplace");
                paths.add(base.resolve("analysis-runs"));
            }
            case ORGANIZER_ARTIFACTS -> {
                java.nio.file.Path base = ws != null
                        ? ws
                        : java.nio.file.Path.of(System.getProperty("user.home"), "ai-analyzer-workplace");
                paths.add(base.resolve("reports"));
                paths.add(base.resolve("pocs"));
            }
            case GRAPH -> {
                // 与 GraphStore 一致：未配置工作区时回落到 ~/ai-analyzer-workplace
                java.nio.file.Path base = ws != null
                        ? ws
                        : java.nio.file.Path.of(System.getProperty("user.home"), "ai-analyzer-workplace");
                paths.add(base.resolve("knowledge-graph.db"));
                paths.add(base.resolve("knowledge-graph.db-wal"));
                paths.add(base.resolve("knowledge-graph.db-shm"));
            }
            case PYTHON_WORKDIR -> {
                // python-workdir 是全局目录，不随项目
                String root = getWorkplaceDirectoryPath();
                if (root != null && !root.isEmpty()) paths.add(java.nio.file.Path.of(root).resolve("python-workdir"));
            }
            case CHAT_HISTORY -> {
                java.nio.file.Path projectFile = host != null ? host.currentChatHistoryFile() : null;
                paths.add(projectFile != null ? projectFile : java.nio.file.Path.of(
                        System.getProperty("user.home"), ".burp_ai_chat_history.dat"));
            }
            case RUNTIME_LOGS -> {
                // 仅内存，无路径
            }
        }
        return paths;
    }

    private void refreshCacheSizes(List<CacheRow> rows, JLabel pathLabel, JLabel statusLabel) {
        // 在 EDT 上读取，后台线程只使用快照；按项目存放的数据统计当前项目
        final String workplace = cacheBaseDir();
        SwingUtilities.invokeLater(() -> pathLabel.setText("当前项目数据目录: "
                + (workplace == null || workplace.isEmpty() ? "(未配置)" : workplace)));
        new SwingWorker<Map<CacheKind, Long>, Void>() {
            @Override
            protected Map<CacheKind, Long> doInBackground() {
                Map<CacheKind, Long> sizes = new java.util.EnumMap<>(CacheKind.class);
                for (CacheKind kind : CacheKind.values()) {
                    if (kind == CacheKind.RUNTIME_LOGS) {
                        sizes.put(kind, -1L);
                        continue;
                    }
                    long total = 0;
                    for (java.nio.file.Path p : cachePaths(kind, workplace)) {
                        total += sizeOf(p);
                    }
                    sizes.put(kind, total);
                }
                return sizes;
            }

            @Override
            protected void done() {
                try {
                    Map<CacheKind, Long> sizes = get();
                    for (CacheRow row : rows) {
                        Long size = sizes.get(row.kind());
                        row.sizeLabel().setText(size == null || size < 0 ? "内存" : formatSize(size));
                    }
                    statusLabel.setText("已刷新");
                } catch (Exception e) {
                    statusLabel.setText("统计失败: " + e.getMessage());
                }
            }
        }.execute();
    }

    private void clearSelectedCaches(List<CacheRow> rows, JLabel statusLabel, Runnable refresh) {
        List<CacheRow> selected = new ArrayList<>();
        for (CacheRow row : rows) {
            if (row.box().isSelected()) selected.add(row);
        }
        if (selected.isEmpty()) {
            statusLabel.setText("请先勾选要清理的缓存类型");
            return;
        }
        final String targetDir = cacheBaseDir();
        final String projectName = host != null ? host.currentProjectName() : null;
        final Runnable releaseGraph = host != null ? host.graphFileReleaserForCurrentProject() : null;
        final java.util.Map<CacheKind, List<java.nio.file.Path>> targets = new java.util.EnumMap<>(CacheKind.class);
        for (CacheRow row : selected) {
            targets.put(row.kind(), cachePaths(row.kind(), targetDir));
        }
        StringBuilder message = new StringBuilder("确定清理以下缓存？该操作不可恢复：\n");
        if (projectName != null) {
            message.append("项目：").append(projectName).append('\n');
        }
        message.append("目录：").append(targetDir == null || targetDir.isEmpty() ? "(未配置)" : targetDir).append('\n');
        for (CacheRow row : selected) {
            message.append("• ").append(row.kind().title).append('\n');
        }
        int choice = JOptionPane.showConfirmDialog(workplaceDirectoryField, message.toString(), "清理缓存",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
        if (choice != JOptionPane.OK_OPTION) {
            return;
        }
        statusLabel.setText("正在清理…");
        new SwingWorker<long[], Void>() {
            @Override
            protected long[] doInBackground() {
                long freed = 0;
                int failures = 0;
                for (CacheRow row : selected) {
                    CacheKind kind = row.kind();
                    if (kind == CacheKind.RUNTIME_LOGS) {
                        continue;
                    }
                    if (kind == CacheKind.GRAPH) {
                        // Windows 下 SQLite 句柄未释放会删不掉；先关闭，下一次使用会自动重建
                        try {
                            if (releaseGraph != null) releaseGraph.run();
                        } catch (Exception ignored) {
                        }
                    }
                    if (kind == CacheKind.AGENT_MEMORY) {
                        // 活着的 agent 会把会话/记忆状态再写回刚删的目录：
                        // 必须先销毁三个运行时，清理才不会“复活”，也符合「等同新会话」
                        try {
                            apiClient.purgeAgentMemory();
                        } catch (Exception ignored) {
                        }
                        if (sidebarApiClient != null) {
                            try {
                                sidebarApiClient.purgeAgentMemory();
                            } catch (Exception ignored) {
                            }
                        }
                        if (organizerApiClient != null) {
                            try {
                                organizerApiClient.purgeAgentMemory();
                            } catch (Exception ignored) {
                            }
                        }
                        // 多会话并行：打开会话的客户端也要销毁运行时，否则会把状态写回刚删的目录
                        for (AgentApiClient client : extraAgentClients()) {
                            if (client == null || client == apiClient || client == sidebarApiClient
                                    || client == organizerApiClient) {
                                continue;
                            }
                            try {
                                client.purgeAgentMemory();
                            } catch (Exception ignored) {
                            }
                        }
                    }
                    for (java.nio.file.Path p : targets.getOrDefault(kind, List.of())) {
                        long size = sizeOf(p);
                        if (deleteRecursively(p)) {
                            // 只统计实际删掉的：被占用删除失败的字节不算“已释放”
                            freed += size;
                        } else {
                            failures++;
                        }
                    }
                }
                return new long[]{freed, failures};
            }

            @Override
            protected void done() {
                try {
                    long[] result = get();
                    if (selected.stream().anyMatch(r -> r.kind() == CacheKind.AGENT_MEMORY)) {
                        // purge 换了会话 id：多会话工作区重建运行时，否则下一轮写进旧会话状态
                        if (host != null) {
                            host.reloadSessionsAfterPurge();
                        }
                        ActiveAnalysisPanel active = activeAnalysisPanel != null ? activeAnalysisPanel
                                : (host != null ? host.getActiveAnalysisPanel() : null);
                        if (active != null) {
                            try {
                                active.syncSessionFromClient();
                            } catch (Exception ignored) {
                            }
                        }
                    }
                    if (selected.stream().anyMatch(r -> r.kind() == CacheKind.RUNTIME_LOGS)) {
                        com.ai.analyzer.util.AppLogBuffer.clear();
                        com.ai.analyzer.util.AppLogBuffer.clearMcpTraffic();
                        com.ai.analyzer.util.DebugContext.clear();
                        com.ai.analyzer.util.TokenUsageTracker.instance().reset();
                    }
                    if (selected.stream().anyMatch(r -> r.kind() == CacheKind.CHAT_HISTORY)) {
                        try {
                            // 聊天记录属于侧栏 agent，清主动 agent 的内存历史会让旧内容在下次保存时写回
                            (sidebarApiClient != null ? sidebarApiClient : apiClient).clearSharedChatUiHistory();
                        } catch (Exception ignored) {
                        }
                    }
                    statusLabel.setText("已清理，释放约 " + formatSize(result[0])
                            + (result[1] > 0 ? "（部分文件被占用未能删除）" : ""));
                    refresh.run();
                } catch (Exception e) {
                    statusLabel.setText("清理失败: " + e.getMessage());
                }
            }
        }.execute();
    }

    private static long sizeOf(java.nio.file.Path path) {
        if (path == null || !java.nio.file.Files.exists(path)) return 0;
        try {
            if (java.nio.file.Files.isRegularFile(path)) {
                return java.nio.file.Files.size(path);
            }
            try (var stream = java.nio.file.Files.walk(path)) {
                return stream.filter(java.nio.file.Files::isRegularFile)
                        .mapToLong(p -> {
                            try {
                                return java.nio.file.Files.size(p);
                            } catch (Exception e) {
                                return 0;
                            }
                        }).sum();
            }
        } catch (Exception e) {
            return 0;
        }
    }

    private static boolean deleteRecursively(java.nio.file.Path path) {
        if (path == null || !java.nio.file.Files.exists(path)) return true;
        boolean ok = true;
        try {
            if (java.nio.file.Files.isDirectory(path)) {
                try (var stream = java.nio.file.Files.walk(path)) {
                    for (java.nio.file.Path p : stream.sorted(java.util.Comparator.reverseOrder()).toList()) {
                        try {
                            java.nio.file.Files.deleteIfExists(p);
                        } catch (Exception e) {
                            ok = false;
                        }
                    }
                }
            } else {
                java.nio.file.Files.deleteIfExists(path);
            }
        } catch (Exception e) {
            return false;
        }
        return ok;
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return String.format(java.util.Locale.ROOT, "%.1f KB", bytes / 1024.0);
        if (bytes < 1024L * 1024 * 1024) return String.format(java.util.Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0);
        return String.format(java.util.Locale.ROOT, "%.2f GB", bytes / 1024.0 / 1024.0 / 1024.0);
    }

    // === Public getters for config values ===

    public String getApiUrl() { return apiUrlField.getText().trim(); }
    public String getApiKey() { return getEffectiveApiKeyFromField(); }
    public String getModel() { return getModelText(); }

    /** Model 下拉框当前文本（可编辑，兼容手输） */
    private String getModelText() {
        if (modelComboBox == null) return "";
        Object item = modelComboBox.getEditor().getItem();
        return item == null ? "" : String.valueOf(item).trim();
    }

    private void setModelText(String model) {
        if (modelComboBox == null) return;
        if (model != null && !model.isBlank()) {
            modelComboBox.setSelectedItem(model.trim());
        }
    }
    public String getCustomParameters() { return customParametersField.getText().trim(); }
    public String getMaxTokens() { return maxTokensField.getText().trim(); }
    public String getTokenBudget() { return tokenBudgetField.getText().trim(); }

    /**
     * 解析单轮上限输入。空/非法时回退默认值；小于 1 一律钳到 1
     * （ReActAgent 要求 maxIters &gt; 0，传 0 会抛 IllegalArgumentException，而非无限循环）。
     */
    private int parseMaxIters(JTextField field, int fallback) {
        String text = field != null ? field.getText().trim() : "";
        if (text.isEmpty()) return fallback;
        try {
            return Math.max(1, Integer.parseInt(text));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public int getActiveMaxIters() {
        return parseMaxIters(activeMaxItersField,
                com.ai.analyzer.agent.runtime.AgentScopeAgentRuntime.DEFAULT_MAX_ITERS);
    }

    public int getPassiveMaxIters() {
        return parseMaxIters(passiveMaxItersField, 15);
    }
    public boolean isSearchEnabled() { return enableSearchCheckBox.isSelected(); }
    public boolean isMcpEnabled() { return enableMcpCheckBox.isSelected(); }
    public boolean isBurpMcpSendToolsEnabled() { return enableBurpMcpSendToolsCheckBox != null && enableBurpMcpSendToolsCheckBox.isSelected(); }
    public String getBurpMcpUrl() { return BurpMcpUrlField.getText().trim(); }
    public String getBurpMcpAuthorization() { return burpMcpAuthorizationField != null ? burpMcpAuthorizationField.getText().trim() : ""; }
    public boolean isRagMcpEnabled() { return enableRagMcpCheckBox.isSelected(); }
    public String getRagMcpDocumentsPath() { return ragMcpDocumentsPathField.getText().trim(); }
    public boolean isFileSystemAccessEnabled() { return enableFileSystemAccessCheckBox.isSelected(); }
    public boolean isChromeMcpEnabled() { return enableChromeMcpCheckBox != null && enableChromeMcpCheckBox.isSelected(); }
    public String getChromeMcpUrl() { return chromeMcpUrlField != null ? chromeMcpUrlField.getText().trim() : ""; }
    public boolean isPreScanEnabled() { return enablePreScanCheckbox != null && enablePreScanCheckbox.isSelected(); }
    public boolean isCliToolEnabled() { return enableCliToolCheckBox != null && enableCliToolCheckBox.isSelected(); }
    public String getCliWhitelist() { return cliWhitelistArea != null ? cliWhitelistArea.getText() : ""; }
    public String getCliToolPrompt() { return cliToolPromptArea != null ? cliToolPromptArea.getText() : ""; }
    public boolean isSkillsEnabled() { return enableSkillsCheckBox != null && enableSkillsCheckBox.isSelected(); }
    public String getSkillsDirectoryPath() { return skillsDirectoryField != null ? skillsDirectoryField.getText().trim() : ""; }
    public SkillManager getSkillManager() { return skillManager; }
    public String getWorkplaceDirectoryPath() { return workplaceDirectoryField != null ? workplaceDirectoryField.getText().trim() : ""; }
    public String getActiveSystemPrompt() { return activeSystemPromptArea != null ? activeSystemPromptArea.getText() : ""; }
    public String getPassiveSystemPrompt() { return passiveSystemPromptArea != null ? passiveSystemPromptArea.getText() : ""; }
    public String getPassiveScanSkipExtensions() { return passiveScanSkipExtensionsArea != null ? passiveScanSkipExtensionsArea.getText() : ""; }
    public String getPassiveScanDomainBlacklist() { return passiveScanDomainBlacklistArea != null ? passiveScanDomainBlacklistArea.getText() : ""; }
    public String getPassiveScanDomainWhitelist() { return passiveScanDomainWhitelistArea != null ? passiveScanDomainWhitelistArea.getText() : ""; }
    public boolean isOrganizerAutoContinue() { return organizerAutoContinueCheckBox == null || organizerAutoContinueCheckBox.isSelected(); }
    public void setOrganizerAutoContinue(boolean enabled) {
        if (organizerAutoContinueCheckBox != null) {
            organizerAutoContinueCheckBox.setSelected(enabled);
        }
    }
    public int getOrganizerMaxRounds() {
        if (organizerRoundsSpinner == null) return 0;
        Object v = organizerRoundsSpinner.getValue();
        return v instanceof Number n ? Math.max(0, n.intValue()) : 0;
    }
    public int getSearchModeIndex() { return searchModeComboBox != null ? searchModeComboBox.getSelectedIndex() : 0; }
    public String getSearchMode() {
        if (searchModeComboBox == null) return "enableSearch";
        return switch (searchModeComboBox.getSelectedIndex()) {
            case 1 -> "tavily";
            case 2 -> "google";
            case 3 -> "duckduckgo";
            default -> "enableSearch";
        };
    }
    public String getTavilyApiKey() { return tavilyApiKeyField != null ? tavilyApiKeyField.getText().trim() : ""; }
    public String getTavilyBaseUrl() { return tavilyBaseUrlField != null ? tavilyBaseUrlField.getText().trim() : ""; }
    public String getGoogleApiKey() { return googleApiKeyField != null ? googleApiKeyField.getText().trim() : ""; }
    public String getGoogleCsi() { return googleCsiField != null ? googleCsiField.getText().trim() : ""; }
    public String getApiProvider() { return (String) apiProviderComboBox.getSelectedItem(); }
    public List<PluginSettings.ApiProfile> getApiProfiles() { return apiProfiles; }
    public boolean isCustomMcpEnabled() { return enableCustomMcpCheckBox != null && enableCustomMcpCheckBox.isSelected(); }
    public String getCustomMcpConfigJson() { return customMcpConfigArea != null ? customMcpConfigArea.getText() : ""; }

    public void setApiKeySecretAndMask(String apiKey) {
        currentApiKeySecret = apiKey != null ? apiKey.trim() : "";
        if (apiKeyField != null) {
            apiKeyField.setText(maskApiKey(currentApiKeySecret));
        }
    }

    public void refreshSkills() {
        if (skillManager == null || skillsDirectoryField == null) return;
        String dir = skillsDirectoryField.getText().trim();
        if (dir.isEmpty()) return;

        skillManager.setSkillsDirectoryPath(dir);
        updateSkillsTable();

        apiClient.setSkillsDirectoryPath(dir);
        if (passiveScanManager != null && passiveScanManager.getApiClient() != null) {
            passiveScanManager.getApiClient().setSkillsDirectoryPath(dir);
        }
    }

    // === Private helpers ===

    private Font createLogFont() {
        String[] candidates = {
                "Microsoft YaHei UI",
                "Microsoft YaHei",
                "SimSun",
                Font.MONOSPACED
        };
        String sample = "中文日志 ABC 123";
        for (String name : candidates) {
            Font font = new Font(name, Font.PLAIN, 12);
            if (font.canDisplayUpTo(sample) < 0) {
                return font;
            }
        }
        return new Font(Font.SANS_SERIF, Font.PLAIN, 12);
    }

    private void applyEditorTheme(JTextComponent component) {
        if (component == null) return;
        Color bg = UIManager.getColor("TextArea.background");
        Color fg = UIManager.getColor("TextArea.foreground");
        Color caret = UIManager.getColor("TextArea.caretForeground");
        if (bg == null) bg = UIManager.getColor("Panel.background");
        if (fg == null) fg = UIManager.getColor("Panel.foreground");
        if (caret == null) caret = fg;
        if (bg != null) component.setBackground(bg);
        if (fg != null) component.setForeground(fg);
        if (caret != null) component.setCaretColor(caret);
    }

    /**
     * 创建配置标签页（第二个标签页）
     * 使用子标签页组织：基础配置、功能开关、系统提示词、被动扫描过滤
     */
    private JPanel createConfigTabPanel() {
        JPanel configPanel = new JPanel(new BorderLayout());

        JTabbedPane subTabs = new JTabbedPane(JTabbedPane.TOP);
        subTabs.addTab("基础配置", createConfigSubTab_Basic());
        subTabs.addTab("功能开关", createConfigSubTab_Features());
        subTabs.addTab("MCP 配置", createConfigSubTab_Mcp());
        subTabs.addTab("联网搜索", createConfigSubTab_Search());
        subTabs.addTab("系统提示词", createConfigSubTab_Prompts());
        subTabs.addTab("被动扫描过滤", createConfigSubTab_Filters());

        configPanel.add(subTabs, BorderLayout.CENTER);
        return configPanel;
    }

    /**
     * 创建 CLI 工具标签页（第三个标签页）
     * 允许配置：是否启用、白名单、工具提示词
     */
    private JPanel createCliTabPanel() {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBorder(BorderFactory.createEmptyBorder(8, 10, 8, 10));

        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(4, 5, 4, 5);
        gbc.anchor = GridBagConstraints.WEST;

        int row = 0;

        // 启用开关
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2; gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        enableCliToolCheckBox = new JCheckBox("启用 CLI 工具（允许 AI 调用本地命令）", false);
        enableCliToolCheckBox.setToolTipText("启用后，AI 可通过 execute 工具执行本地 shell 命令（建议谨慎开启）");
        enableCliToolCheckBox.addActionListener(e -> {
            boolean enabled = enableCliToolCheckBox.isSelected();
            if (cliWhitelistArea != null) cliWhitelistArea.setEnabled(enabled);
            if (cliToolPromptArea != null) cliToolPromptArea.setEnabled(enabled);
            apiClient.setEnableCliTool(enabled);
        });
        panel.add(enableCliToolCheckBox, gbc);

        row++;

        // 沙箱开关：只约束文件工具的路径，与上面的 CLI 命令无关
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2; gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        enableFileSystemSandboxCheckBox = new JCheckBox("开启文件沙箱（限制文件工具只能访问工作区内路径）", false);
        enableFileSystemSandboxCheckBox.setToolTipText(
                "默认关闭：文件工具（read_file/write_file/edit_file/glob_files）可读写任意路径。"
                        + "勾选后限制在工作区与 project 根内，写其它位置会被系统拒绝。");
        enableFileSystemSandboxCheckBox.addActionListener(e -> {
            boolean sandbox = enableFileSystemSandboxCheckBox.isSelected();
            apiClient.setEnableFileSystemSandbox(sandbox);
            updateSandboxStateLabel(sandbox);
        });
        panel.add(enableFileSystemSandboxCheckBox, gbc);

        row++;

        // 当前沙箱状态显式提示
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2; gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        sandboxStateLabel = new JLabel(" ");
        sandboxStateLabel.setFont(new Font("Microsoft YaHei", Font.BOLD, 12));
        panel.add(sandboxStateLabel, gbc);

        row++;

        // 工具白名单
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 1; gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0;
        panel.add(new JLabel("推荐工具（每行一个）:"), gbc);

        cliWhitelistArea = new JTextArea(10, 60);
        cliWhitelistArea.setFont(new Font("Consolas", Font.PLAIN, 12));
        cliWhitelistArea.setLineWrap(false);
        cliWhitelistArea.setToolTipText("每行一个推荐给 AI 使用的工具，如 python、curl、nmap、sqlmap。"
                + "注意：这只是写进系统提示词的软性建议，execute 工具本身不拦截任何命令。");
        JScrollPane whitelistScroll = new JScrollPane(cliWhitelistArea);
        gbc.gridx = 1; gbc.fill = GridBagConstraints.BOTH; gbc.weightx = 1.0;
        panel.add(whitelistScroll, gbc);

        row++;

        // 提示词
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 1; gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0;
        panel.add(new JLabel("工具提示词（可选）:"), gbc);

        cliToolPromptArea = new JTextArea(8, 60);
        cliToolPromptArea.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        cliToolPromptArea.setLineWrap(true);
        cliToolPromptArea.setWrapStyleWord(true);
        cliToolPromptArea.setToolTipText("写给 AI 的额外约束/用法，例如：只能读取指定目录、先用 -h 查看参数、不要执行破坏性命令等");
        JScrollPane promptScroll = new JScrollPane(cliToolPromptArea);
        gbc.gridx = 1; gbc.fill = GridBagConstraints.BOTH; gbc.weightx = 1.0;
        panel.add(promptScroll, gbc);

        row++;

        // 说明
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2; gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        JTextArea hint = new JTextArea(
                "说明:\n" +
                "• 启用后，AI 可通过 execute 工具执行任意本地 shell 命令（cmd.exe / sh），没有命令级白名单。\n" +
                "• 为避免上下文过长，命令输出会被自动截断。\n" +
                "• 权限模式固定为 BYPASS（最大权限）：所有工具调用直接执行，不会弹确认框，不会出现等待确认而卡住的情况。\n" +
                "• 文件沙箱只约束「文件工具能访问哪些路径」，与命令执行、权限模式都无关；"
                        + "shell 的 PATH 已自动补全，python/py/curl/where 可直接调用。\n" +
                "• 「工具提示词」是写给 AI 的额外约束（软性提示），用于限制它的行为习惯，不是强制拦截。");
        hint.setEditable(false);
        hint.setOpaque(false);
        hint.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        hint.setForeground(UIManager.getColor("Label.disabledForeground"));
        hint.setBorder(BorderFactory.createEmptyBorder(8, 0, 0, 0));
        panel.add(hint, gbc);

        // 初始禁用（等 applySettings 再打开）
        cliWhitelistArea.setEnabled(false);
        cliToolPromptArea.setEnabled(false);
        updateSandboxStateLabel(false);

        // 底部填充
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2;
        gbc.weighty = 1.0; gbc.fill = GridBagConstraints.BOTH;
        panel.add(new JLabel(), gbc);

        return panel;
    }

    /**
     * 显式展示当前沙箱状态。模型侧拿到的系统提示词也按同一状态生成
     * （见 {@code SystemPromptBuilder.sandboxEnabled}），避免 UI 与实际行为不一致。
     */
    private void updateSandboxStateLabel(boolean sandboxEnabled) {
        if (sandboxStateLabel == null) return;
        if (sandboxEnabled) {
            sandboxStateLabel.setText("当前：文件沙箱已开启 — 文件工具只能访问工作区内路径");
            sandboxStateLabel.setForeground(new Color(180, 100, 0));
        } else {
            sandboxStateLabel.setText("当前：沙箱已关闭 — 文件工具可读写任意路径");
            sandboxStateLabel.setForeground(new Color(0, 120, 0));
        }
    }

    private JPanel createSkillsTabPanel() {
        JPanel panel = new JPanel(new BorderLayout(8, 8));
        panel.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        JPanel controlPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 4));

        enableSkillsCheckBox = new JCheckBox("启用 Skills");
        enableSkillsCheckBox.addActionListener(e -> {
            boolean enabled = enableSkillsCheckBox.isSelected();
            apiClient.setEnableSkills(enabled);
            if (passiveScanManager != null && passiveScanManager.getApiClient() != null) {
                passiveScanManager.getApiClient().setEnableSkills(enabled);
            }
            skillsDirectoryField.setEnabled(enabled);
            if (skillsTable != null) skillsTable.setEnabled(enabled);
        });
        controlPanel.add(enableSkillsCheckBox);

        skillsDirectoryField = new JTextField(40);
        skillsDirectoryField.setEnabled(false);
        controlPanel.add(new JLabel("目录:"));
        controlPanel.add(skillsDirectoryField);

        refreshSkillsButton = new JButton("刷新");
        refreshSkillsButton.addActionListener(e -> refreshSkills());
        controlPanel.add(refreshSkillsButton);

        createExampleSkillButton = new JButton("创建示例技能");
        createExampleSkillButton.addActionListener(e -> createExampleSkill());
        controlPanel.add(createExampleSkillButton);

        panel.add(controlPanel, BorderLayout.NORTH);

        JSplitPane splitPane = new JSplitPane(JSplitPane.VERTICAL_SPLIT);

        String[] columnNames = {"技能名称", "描述", "启用", "工具数"};
        skillsTableModel = new DefaultTableModel(columnNames, 0) {
            @Override
            public boolean isCellEditable(int row, int column) {
                return column == 2;
            }
            @Override
            public Class<?> getColumnClass(int columnIndex) {
                return columnIndex == 2 ? Boolean.class : String.class;
            }
        };
        skillsTable = new JTable(skillsTableModel);
        skillsTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        skillsTable.getColumnModel().getColumn(0).setPreferredWidth(120);
        skillsTable.getColumnModel().getColumn(1).setPreferredWidth(300);
        skillsTable.getColumnModel().getColumn(2).setPreferredWidth(50);
        skillsTable.getColumnModel().getColumn(3).setPreferredWidth(50);
        skillsTable.getSelectionModel().addListSelectionListener((ListSelectionEvent e) -> {
            if (!e.getValueIsAdjusting()) {
                updateSkillPreview();
            }
        });
        skillsTableModel.addTableModelListener(e -> {
            if (e.getType() == javax.swing.event.TableModelEvent.UPDATE && e.getColumn() == 2) {
                int row = e.getFirstRow();
                String name = (String) skillsTableModel.getValueAt(row, 0);
                boolean enabled = (Boolean) skillsTableModel.getValueAt(row, 2);
                if (skillManager != null) {
                    skillManager.setSkillEnabled(name, enabled);
                }
            }
        });

        JScrollPane tableScroll = new JScrollPane(skillsTable);
        splitPane.setTopComponent(tableScroll);

        skillPreviewPane = new JTextArea();
        skillPreviewPane.setEditable(false);
        skillPreviewPane.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        JScrollPane previewScroll = new JScrollPane(skillPreviewPane);
        previewScroll.setBorder(BorderFactory.createTitledBorder("技能预览"));
        splitPane.setBottomComponent(previewScroll);

        splitPane.setResizeWeight(0.6);
        splitPane.setDividerLocation(300);
        panel.add(splitPane, BorderLayout.CENTER);

        skillManager = new SkillManager();
        if (api != null) skillManager.setApi(api);

        return panel;
    }

    private void updateSkillsTable() {
        if (skillsTableModel == null || skillManager == null) return;
        skillsTableModel.setRowCount(0);
        for (Skill skill : skillManager.getAllSkills()) {
            skillsTableModel.addRow(new Object[]{
                    skill.getName(),
                    skill.getShortDescription(),
                    skill.isEnabled(),
                    skill.getToolCount()
            });
        }
    }

    private void updateSkillPreview() {
        if (skillPreviewPane == null || skillsTable == null || skillManager == null) return;
        int row = skillsTable.getSelectedRow();
        if (row < 0) {
            skillPreviewPane.setText("");
            return;
        }
        String name = (String) skillsTableModel.getValueAt(row, 0);
        Skill skill = skillManager.getSkill(name);
        if (skill != null) {
            StringBuilder sb = new StringBuilder();
            sb.append("名称: ").append(skill.getName()).append("\n");
            sb.append("描述: ").append(skill.getDescription()).append("\n");
            sb.append("路径: ").append(skill.getFilePath() != null ? skill.getFilePath() : "N/A").append("\n\n");
            sb.append("--- 内容 ---\n\n");
            sb.append(skill.getContent() != null ? skill.getContent() : "(无内容)");
            skillPreviewPane.setText(sb.toString());
            skillPreviewPane.setCaretPosition(0);
        }
    }

    private void createExampleSkill() {
        if (skillsDirectoryField == null) return;
        String dir = skillsDirectoryField.getText().trim();
        if (dir.isEmpty()) {
            JOptionPane.showMessageDialog(null, "请先设置 Skills 目录", "提示", JOptionPane.WARNING_MESSAGE);
            return;
        }
        File skillDir = new File(dir, "example-scanner");
        if (skillDir.exists()) {
            JOptionPane.showMessageDialog(null, "示例技能目录已存在: " + skillDir.getAbsolutePath(), "提示", JOptionPane.INFORMATION_MESSAGE);
            return;
        }
        skillDir.mkdirs();
        File skillMd = new File(skillDir, "SKILL.md");
        String skillContent = "---\n" +
                "name: example-scanner\n" +
                "description: 示例安全扫描技能 — 当需要对目标进行基础信息收集时使用\n" +
                "tools:\n" +
                "  - name: port_scan\n" +
                "    description: 使用 nmap 进行端口扫描\n" +
                "    command: \"nmap\"\n" +
                "    args: \"-sV -p {ports} {target}\"\n" +
                "    working_dir: \".\"\n" +
                "    timeout: 300\n" +
                "    parameters:\n" +
                "      - name: target\n" +
                "        type: string\n" +
                "        description: 目标IP或域名\n" +
                "        required: true\n" +
                "      - name: ports\n" +
                "        type: string\n" +
                "        description: 端口范围\n" +
                "        required: false\n" +
                "        default: \"1-1000\"\n" +
                "---\n" +
                "# Example Scanner\n\n" +
                "## 功能概述\n" +
                "这是一个示例技能，用于演示 Skills 系统的基本用法。\n\n" +
                "## 使用说明\n" +
                "1. 当用户请求对目标进行端口扫描时，使用 `port_scan` 工具\n" +
                "2. 分析扫描结果并报告开放端口\n\n" +
                "## 注意事项\n" +
                "- 请确保 nmap 已安装并在 PATH 中\n" +
                "- 扫描结果可能因防火墙规则而不完整\n";
        try {
            java.nio.file.Files.writeString(skillMd.toPath(), skillContent);
            JOptionPane.showMessageDialog(null, "示例技能已创建: " + skillMd.getAbsolutePath(), "成功", JOptionPane.INFORMATION_MESSAGE);
            refreshSkills();
        } catch (Exception ex) {
            JOptionPane.showMessageDialog(null, "创建失败: " + ex.getMessage(), "错误", JOptionPane.ERROR_MESSAGE);
        }
    }

    private JPanel createConfigSubTab_Basic() {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBorder(BorderFactory.createEmptyBorder(8, 10, 8, 10));
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(4, 5, 4, 5);
        gbc.anchor = GridBagConstraints.WEST;
        int row = 0;

        gbc.gridx = 0; gbc.gridy = row;
        gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(new JLabel("API 配置档案:"), gbc);
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        apiProfileComboBox = new JComboBox<>();
        apiProfileComboBox.setToolTipText("保存多套 API Provider / URL / Key / Model，便于一键切换");
        panel.add(apiProfileComboBox, gbc);
        gbc.gridx = 2; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        JPanel profileButtons = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        JButton applyProfileButton = new JButton("应用");
        JButton saveProfileButton = new JButton("保存当前");
        JButton deleteProfileButton = new JButton("删除");
        applyProfileButton.addActionListener(e -> applySelectedApiProfile());
        saveProfileButton.addActionListener(e -> saveCurrentApiProfile());
        deleteProfileButton.addActionListener(e -> deleteSelectedApiProfile());
        profileButtons.add(applyProfileButton);
        profileButtons.add(saveProfileButton);
        profileButtons.add(deleteProfileButton);
        panel.add(profileButtons, gbc);

        // API 提供者
        row++;
        gbc.gridx = 0; gbc.gridy = row;
        gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(new JLabel("API 提供者:"), gbc);
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        String[] providers = {"DashScope", "OpenAI兼容", "Anthropic兼容", "OpenCode Go", "OpenCode 匿名(免费)"};
        apiProviderComboBox = new JComboBox<>(providers);
        apiProviderComboBox.setSelectedIndex(0);
        apiProviderComboBox.addActionListener(e -> {
            String sel = (String) apiProviderComboBox.getSelectedItem();
            apiClient.setApiProvider(sel);
            boolean isToolSearch = searchModeComboBox != null && searchModeComboBox.getSelectedIndex() >= 1;
            if ("DashScope".equals(sel)) {
                if (apiUrlField.getText().contains("openai.com") || apiUrlField.getText().contains("anthropic.com") || apiUrlField.getText().contains("opencode.ai") || apiUrlField.getText().isEmpty())
                    apiUrlField.setText("https://dashscope.aliyuncs.com/api/v1");
            } else if ("Anthropic兼容".equals(sel)) {
                if (apiUrlField.getText().contains("dashscope") || apiUrlField.getText().contains("openai.com") || apiUrlField.getText().contains("opencode.ai") || apiUrlField.getText().isEmpty())
                    apiUrlField.setText("https://api.anthropic.com");
            } else if ("OpenCode Go".equals(sel)) {
                if (apiUrlField.getText().contains("dashscope") || apiUrlField.getText().contains("openai.com") || apiUrlField.getText().contains("anthropic.com") || apiUrlField.getText().contains("/inference") || apiUrlField.getText().isEmpty())
                    apiUrlField.setText("https://opencode.ai/zen/go/v1");
            } else if ("OpenCode 匿名(免费)".equals(sel)) {
                // 匿名通道：官方 free tier，无需 key（凭证固定 public），免费额度按出口 IP 限制
                if (apiUrlField.getText().contains("dashscope") || apiUrlField.getText().contains("openai.com") || apiUrlField.getText().contains("anthropic.com") || apiUrlField.getText().contains("/zen/go") || apiUrlField.getText().isEmpty())
                    apiUrlField.setText("https://opencode.ai/inference/v1");
            } else {
                if (apiUrlField.getText().contains("dashscope") || apiUrlField.getText().contains("anthropic.com") || apiUrlField.getText().contains("opencode.ai") || apiUrlField.getText().isEmpty())
                    apiUrlField.setText("https://api.openai.com/v1");
            }
        });
        apiProviderComboBox.setToolTipText("选择 API 提供者：DashScope（通义千问）、OpenAI 兼容格式、Anthropic 兼容（Claude）、OpenCode Go（opencode.ai 套餐）、OpenCode 匿名(免费)（无需 Key，官方 free tier，仅 free 模型，免费额度按 IP 限制，建议挂代理使用）");
        panel.add(apiProviderComboBox, gbc);

        // API URL
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(new JLabel("API URL:"), gbc);
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        apiUrlField = new JTextField("https://dashscope.aliyuncs.com/api/v1", 30);
        panel.add(apiUrlField, gbc);

        // API Key
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(new JLabel("API Key:"), gbc);
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        apiKeyField = new JTextField("", 30);
        panel.add(apiKeyField, gbc);

        // Model（可编辑下拉框：从 API 获取模型列表选择，或手输自定义）
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(new JLabel("Model:"), gbc);
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        modelComboBox = new JComboBox<>(modelComboModel);
        modelComboBox.setEditable(true);
        modelComboBox.setPreferredSize(new Dimension(240, 26));
        modelComboBox.setToolTipText("模型名：可点「获取模型」下拉选择当前 API 提供的模型，或直接手输（如 qwen-max / gpt-4o / claude-sonnet-...）。不填回退默认。");
        modelComboModel.addElement("qwen-max");
        panel.add(modelComboBox, gbc);
        gbc.gridx = 2; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        JPanel modelButtons = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        JButton fetchModelsButton = new JButton("获取模型");
        fetchModelsButton.setToolTipText("调用当前 API Provider 的模型列表接口（DashScope / OpenAI 兼容 GET /models），结果填入下拉框");
        fetchModelsButton.addActionListener(e -> refreshAvailableModels());
        modelButtons.add(fetchModelsButton);
        modelLoadingLabel = new JLabel("");
        modelLoadingLabel.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        modelLoadingLabel.setForeground(new Color(0x2a7de1));
        modelButtons.add(modelLoadingLabel);
        panel.add(modelButtons, gbc);
        modelComboBox.addActionListener(e -> updateThinkingEffortHint());

        // 模型思考强度：默认不发送，low/medium/high 按 provider 映射到 reasoning_effort / thinking_budget
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 1;
        gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(new JLabel("思考强度:"), gbc);
        gbc.gridx = 1; gbc.gridwidth = 2; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        JPanel effortPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        thinkingEffortComboBox = new JComboBox<>(new String[]{
                EFFORT_DEFAULT_LABEL, labelFromEffort("low"), labelFromEffort("medium"), labelFromEffort("high")});
        thinkingEffortComboBox.setPreferredSize(new Dimension(170, 26));
        thinkingEffortComboBox.setToolTipText("<html>模型思考强度（reasoning effort）：<br/>"
                + "OpenAI 兼容 / OpenCode / DeepSeek：顶层 reasoning_effort<br/>"
                + "（网关支持 none / minimal / low / medium / high / extra / xhigh / max；<br/>"
                + "模型元数据声明了档位时会自动扩展下拉）<br/>"
                + "DashScope：enable_thinking=true，thinking_budget = 1024 / 4096 / 8192（超出 high 的档位统一 8192）<br/>"
                + "Anthropic：AgentScope 2.0.5 会丢失 thinking 签名，暂不下发（选择后仅记录日志）</html>");
        thinkingEffortComboBox.addActionListener(e -> {
            if (updatingEffortCombo) return;
            apiClient.setThinkingEffort(effortFromLabel((String) thinkingEffortComboBox.getSelectedItem()));
        });
        effortPanel.add(thinkingEffortComboBox);
        thinkingEffortHintLabel = new JLabel("");
        thinkingEffortHintLabel.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        thinkingEffortHintLabel.setForeground(new Color(0x666666));
        effortPanel.add(thinkingEffortHintLabel);
        panel.add(effortPanel, gbc);
        gbc.gridwidth = 1;

        // max_tokens
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(new JLabel("max_tokens:"), gbc);
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        maxTokensField = new JTextField("", 30);
        maxTokensField.setToolTipText("显式指定上下文预算；留空时将自动读取自定义参数、模型元数据或默认规则");
        panel.add(maxTokensField, gbc);

        // Token 预算（扫描周期）
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(new JLabel("Token 预算:"), gbc);
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        tokenBudgetField = new JTextField("", 30);
        tokenBudgetField.setToolTipText("扫描周期累计输入 Token（含缓存）预算上限；0 或留空表示不限制。用尽后自动跳过新的分析调用");
        panel.add(tokenBudgetField, gbc);

        // 主动分析：ReAct 循环单轮上限
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(new JLabel("主动单轮上限:"), gbc);
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        activeMaxItersField = new JTextField("", 30);
        activeMaxItersField.setToolTipText(
                "主动分析/侧栏 Agent 单轮内最多「思考+调用工具」的次数。"
                        + "用满后 AgentScope 会让模型停下做总结，表现为半途询问是否继续；默认 60。"
                        + "必须大于 0（填 0 不会被当作无限循环，会被拒绝）。");
        panel.add(activeMaxItersField, gbc);

        // 被动扫描：ReAct 循环单轮上限
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(new JLabel("被动单轮上限:"), gbc);
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        passiveMaxItersField = new JTextField("", 30);
        passiveMaxItersField.setToolTipText("被动扫描单条请求分析允许的最大迭代次数，默认 15；必须大于 0");
        panel.add(passiveMaxItersField, gbc);

        // 自定义参数
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(new JLabel("自定义参数:"), gbc);
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        customParametersField = new JTextField("", 30);
        customParametersField.setToolTipText("<html><b>自定义参数（JSON 格式，透传到 API）</b><br/>" +
            "temperature, top_p, max_tokens, frequency_penalty 等<br/>" +
            "Ollama: {\"options\": {\"num_ctx\": 8192}, \"keep_alive\": \"30m\"}</html>");
        panel.add(customParametersField, gbc);

        // Workplace 目录
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 1;
        gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(new JLabel("Workplace 目录:"), gbc);
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        workplaceDirectoryField = new JTextField("", 30);
        workplaceDirectoryField.setToolTipText("统一工作目录，自动派生：rag / python-workdir / .cache");
        // 只在确认时生效（回车/失焦/浏览/加载设置）：逐键推送会把半截路径当成工作区，
        // 反复关库、销毁正在运行的 agent，并在半截目录下建出空库
        workplaceDirectoryField.addActionListener(e -> applyWorkplaceToDerivedPaths(true, false));
        workplaceDirectoryField.addFocusListener(new java.awt.event.FocusAdapter() {
            @Override
            public void focusLost(java.awt.event.FocusEvent e) {
                // 临时失焦（切到别的窗口）时用户可能还没输完，不应用半截路径
                if (!e.isTemporary()) applyWorkplaceToDerivedPaths(true, false);
            }
        });
        panel.add(workplaceDirectoryField, gbc);
        gbc.gridx = 2; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        browseWorkplaceDirButton = new JButton("浏览...");
        browseWorkplaceDirButton.addActionListener(e -> browseWorkplaceDirectory());
        panel.add(browseWorkplaceDirButton, gbc);

        // Workplace 快捷按钮 + 保存/加载
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 3;
        gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        JPanel actionsPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        JButton openWorkplaceRootButton = new JButton("打开 Workplace 目录");
        openWorkplaceRootButton.addActionListener(e -> openWorkplaceRootDirectory());
        saveSettingsButton = new JButton("保存设置");
        loadSettingsButton = new JButton("加载设置");
        saveSettingsButton.addActionListener(e -> saveSettings());
        loadSettingsButton.addActionListener(e -> loadSettings());
        actionsPanel.add(openWorkplaceRootButton);
        actionsPanel.add(Box.createHorizontalStrut(20));
        actionsPanel.add(saveSettingsButton);
        actionsPanel.add(loadSettingsButton);
        panel.add(actionsPanel, gbc);

        // 底部填充
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 3;
        gbc.weighty = 1.0; gbc.fill = GridBagConstraints.BOTH;
        panel.add(new JLabel(), gbc);

        // 表单限宽并左对齐：GridBagLayout 的第 1 列 weightx=1.0 会把输入框拉伸到整个窗口宽度，
        // 宽屏下既难看也难对齐。把表单固定为 700px 宽放进左上角，内容超高时可滚动。
        panel.setPreferredSize(new Dimension(700, panel.getPreferredSize().height));
        JPanel holder = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 0));
        holder.add(panel);
        JScrollPane scroll = new JScrollPane(holder,
                ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.setBorder(BorderFactory.createEmptyBorder());
        scroll.getVerticalScrollBar().setUnitIncrement(16);
        JPanel wrapper = new JPanel(new BorderLayout());
        wrapper.add(scroll, BorderLayout.CENTER);
        return wrapper;
    }

    private void refreshApiProfileCombo() {
        if (apiProfileComboBox == null) return;
        Object selected = apiProfileComboBox.getSelectedItem();
        apiProfileComboBox.removeAllItems();
        for (PluginSettings.ApiProfile profile : apiProfiles) {
            if (profile != null && !profile.getName().isBlank()) {
                apiProfileComboBox.addItem(profile.getName());
            }
        }
        if (selected != null) {
            apiProfileComboBox.setSelectedItem(selected);
        }
    }

    private void saveCurrentApiProfile() {
        String defaultName = ((String) apiProviderComboBox.getSelectedItem()) + " / " + getModelText();
        String name = JOptionPane.showInputDialog(null, "配置档案名称:", defaultName);
        if (name == null || name.trim().isEmpty()) return;
        name = name.trim();

        PluginSettings.ApiProfile profile = new PluginSettings.ApiProfile(
                name,
                (String) apiProviderComboBox.getSelectedItem(),
                apiUrlField.getText().trim(),
                getEffectiveApiKeyFromField(),
                getModelText(),
                customParametersField.getText().trim()
        );

        int existing = findApiProfileIndex(name);
        if (existing >= 0) {
            apiProfiles.set(existing, profile);
        } else {
            apiProfiles.add(profile);
        }
        refreshApiProfileCombo();
        apiProfileComboBox.setSelectedItem(name);
        api.logging().logToOutput("API 配置档案已保存: " + name);
        saveSettings();
    }

    private void applySelectedApiProfile() {
        PluginSettings.ApiProfile profile = getSelectedApiProfile();
        if (profile == null) return;

        apiProviderComboBox.setSelectedItem(profile.getApiProvider());
        apiUrlField.setText(profile.getApiUrl());
        setApiKeySecretAndMask(profile.getApiKey());
        setModelText(profile.getModel());
        customParametersField.setText(profile.getCustomParameters());

        apiClient.setApiProvider(profile.getApiProvider());
        apiClient.setApiUrl(profile.getApiUrl());
        apiClient.setApiKey(profile.getApiKey());
        apiClient.setModel(profile.getModel());
        apiClient.setCustomParameters(profile.getCustomParameters());
        syncApiConfigToPassiveScan();
        api.logging().logToOutput("已应用 API 配置档案: " + profile.getName());
    }

    private void deleteSelectedApiProfile() {
        PluginSettings.ApiProfile profile = getSelectedApiProfile();
        if (profile == null) return;
        int result = JOptionPane.showConfirmDialog(null,
                "确定删除 API 配置档案？\n" + profile.getName(),
                "确认删除",
                JOptionPane.YES_NO_OPTION);
        if (result != JOptionPane.YES_OPTION) return;
        apiProfiles.removeIf(p -> p != null && profile.getName().equals(p.getName()));
        refreshApiProfileCombo();
        // 删除必须立即落盘：否则重启后档案从旧设置文件里复活
        saveSettings();
        api.logging().logToOutput("API 配置档案已删除: " + profile.getName());
    }

    private PluginSettings.ApiProfile getSelectedApiProfile() {
        if (apiProfileComboBox == null || apiProfileComboBox.getSelectedItem() == null) return null;
        String name = apiProfileComboBox.getSelectedItem().toString();
        return apiProfiles.stream()
                .filter(p -> p != null && name.equals(p.getName()))
                .findFirst()
                .orElse(null);
    }

    private int findApiProfileIndex(String name) {
        for (int i = 0; i < apiProfiles.size(); i++) {
            PluginSettings.ApiProfile profile = apiProfiles.get(i);
            if (profile != null && name.equals(profile.getName())) {
                return i;
            }
        }
        return -1;
    }

    private String getEffectiveApiKeyFromField() {
        if (apiKeyField == null) return currentApiKeySecret != null ? currentApiKeySecret : "";
        String displayed = apiKeyField.getText() != null ? apiKeyField.getText().trim() : "";
        String masked = maskApiKey(currentApiKeySecret);
        if (!displayed.isEmpty() && !displayed.equals(masked)) {
            currentApiKeySecret = displayed;
            return displayed;
        }
        return currentApiKeySecret != null ? currentApiKeySecret : "";
    }

    private String maskApiKey(String apiKey) {
        if (apiKey == null || apiKey.isBlank()) return "";
        String key = apiKey.trim();
        if (key.length() <= 8) return "********";
        return key.substring(0, Math.min(6, key.length()))
                + "****"
                + key.substring(Math.max(6, key.length() - 4));
    }

    // ========== 获取当前 LLM API 的可用模型列表 ==========

    /**
     * 调用当前 API Provider 的“模型列表”接口获取可用模型，填入 Model 下拉框（后台线程，避免 UI 卡死）。
     * 支持：DashScope（OpenAI 兼容 /models）、OpenAI 兼容（GET /models）、Anthropic 兼容（GET /v1/models）。
     */
    private void refreshAvailableModels() {
        final String provider = apiProviderComboBox != null ? String.valueOf(apiProviderComboBox.getSelectedItem()) : "";
        final String apiUrl = apiUrlField != null ? apiUrlField.getText().trim() : "";
        final String apiKey = getEffectiveApiKeyFromField();

        if (modelLoadingLabel != null) {
            modelLoadingLabel.setText("获取中…");
        }
        new Thread(() -> {
            java.util.List<ModelListFetcher.ModelEntry> entries = fetchModelEntries(provider, apiUrl, apiKey);
            SwingUtilities.invokeLater(() -> {
                if (modelLoadingLabel != null) {
                    modelLoadingLabel.setText("");
                }
                if (entries == null || entries.isEmpty()) {
                    api.logging().logToOutput("[Settings] 未能从当前 API 获取模型列表（请检查 URL / Key / 网络）");
                    return;
                }
                String current = getModelText();
                java.util.List<String> list = new ArrayList<>();
                modelEntriesById.clear();
                for (ModelListFetcher.ModelEntry entry : entries) {
                    list.add(entry.id());
                    modelEntriesById.put(entry.id(), entry);
                }
                String prevSelected = null;
                Object sel = modelComboBox.getSelectedItem();
                if (sel != null) prevSelected = String.valueOf(sel);
                modelComboModel.removeAllElements();
                for (String m : list) {
                    modelComboModel.addElement(m);
                }
                // 尽量恢复原选中；否则回退到模型名前缀（如 qwen）的第一个
                if (prevSelected != null && modelComboModel.getIndexOf(prevSelected) >= 0) {
                    modelComboBox.setSelectedItem(prevSelected);
                } else if (!current.isEmpty()) {
                    String prefix = current.split("-")[0];
                    for (int i = 0; i < modelComboModel.getSize(); i++) {
                        if (modelComboModel.getElementAt(i).startsWith(prefix)) {
                            modelComboBox.setSelectedItem(modelComboModel.getElementAt(i));
                            break;
                        }
                    }
                }
                updateThinkingEffortHint();
                api.logging().logToOutput("[Settings] 获取到 " + list.size() + " 个可用模型");
            });
        }, "fetch-models").start();
    }

    /** 同步调模型列表接口，返回条目（含思考强度能力提示）；失败返回空列表。 */
    private java.util.List<ModelListFetcher.ModelEntry> fetchModelEntries(String provider, String apiUrl, String apiKey) {
        try {
            java.util.List<ModelListFetcher.ModelEntry> models = ModelListFetcher.fetchModelsDetailed(provider, apiUrl, apiKey);
            if (models.isEmpty()) {
                api.logging().logToError("[Settings] 模型列表响应为空: "
                        + ModelListFetcher.endpoint(provider, apiUrl));
                return java.util.Collections.emptyList();
            }
            return models;
        } catch (Exception e) {
            api.logging().logToError("[Settings] 获取模型列表失败: " + e.getMessage());
            return java.util.Collections.emptyList();
        }
    }

    static final String EFFORT_DEFAULT_LABEL = "默认（不发送）";

    /** 下拉标签 → 存储值（"" / none / minimal / low / medium / high / extra / xhigh / max）。 */
    static String effortFromLabel(String label) {
        if (label == null) return "";
        String l = label.trim();
        int open = l.lastIndexOf('(');
        int close = l.lastIndexOf(')');
        if (open >= 0 && close > open) {
            String code = l.substring(open + 1, close).trim().toLowerCase(java.util.Locale.ROOT);
            if (!code.isEmpty()) return code;
        }
        // 兼容旧版纯中文标签
        switch (l) {
            case "低": return "low";
            case "中": return "medium";
            case "高": return "high";
            default: return "";
        }
    }

    static String labelFromEffort(String effort) {
        if (effort == null) return EFFORT_DEFAULT_LABEL;
        switch (effort.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "none": return "不思考 (none)";
            case "minimal": return "最少 (minimal)";
            case "low": return "低 (low)";
            case "medium": return "中 (medium)";
            case "high": return "高 (high)";
            case "extra": return "额外 (extra)";
            case "xhigh": return "极高 (xhigh)";
            case "max": return "最高 (max)";
            default: return EFFORT_DEFAULT_LABEL;
        }
    }

    /**
     * 模型元数据声明了可选档位时，重建下拉为「默认 + 网关声明的档位」；
     * 没有元数据时回退静态 低/中/高（用户 2026-12-14 的选择）。
     * 已选档位即使不在新列表里也保留，避免切模型时丢失配置。
     */
    private void refreshThinkingEffortOptions(ModelListFetcher.ModelEntry entry) {
        if (thinkingEffortComboBox == null) return;
        java.util.List<String> levels = entry != null && Boolean.TRUE.equals(entry.reasoningSupported())
                && !entry.efforts().isEmpty()
                ? entry.efforts() : java.util.List.of("low", "medium", "high");
        String current = effortFromLabel((String) thinkingEffortComboBox.getSelectedItem());
        java.util.List<String> labels = new ArrayList<>();
        labels.add(EFFORT_DEFAULT_LABEL);
        for (String e : levels) {
            String l = labelFromEffort(e);
            if (!labels.contains(l)) labels.add(l);
        }
        if (!current.isEmpty() && !labels.contains(labelFromEffort(current))) {
            labels.add(labelFromEffort(current));
        }
        boolean same = labels.size() == thinkingEffortComboBox.getItemCount();
        for (int i = 0; same && i < labels.size(); i++) {
            same = labels.get(i).equals(thinkingEffortComboBox.getItemAt(i));
        }
        if (same) return;
        updatingEffortCombo = true;
        try {
            thinkingEffortComboBox.removeAllItems();
            for (String l : labels) thinkingEffortComboBox.addItem(l);
            thinkingEffortComboBox.setSelectedItem(labelFromEffort(current));
        } finally {
            updatingEffortCombo = false;
        }
    }

    /**
     * 模型列表接口若返回了思考强度能力（OpenRouter 风格 supported_parameters、
     * capabilities、reasoning_effort 列表等），在「思考强度」旁给出提示并扩展下拉档位；
     * 没有元数据时明确告诉用户手动选择即可，下拉始终可用。
     */
    private void updateThinkingEffortHint() {
        if (thinkingEffortHintLabel == null) return;
        String model = getModelText();
        ModelListFetcher.ModelEntry entry = modelEntriesById.get(model);
        refreshThinkingEffortOptions(entry);
        if (entry == null) {
            thinkingEffortHintLabel.setText("");
            return;
        }
        if (Boolean.TRUE.equals(entry.reasoningSupported())) {
            String levels = entry.efforts().isEmpty()
                    ? "low/medium/high" : String.join("/", entry.efforts());
            thinkingEffortHintLabel.setText("API 元数据：支持思考强度（" + levels + "）");
            thinkingEffortHintLabel.setForeground(new Color(0x1f7a3d));
        } else if (Boolean.FALSE.equals(entry.reasoningSupported())) {
            thinkingEffortHintLabel.setText("API 元数据：未声明思考强度支持（仍可手动选择）");
            thinkingEffortHintLabel.setForeground(new Color(0x8a6d1f));
        } else {
            thinkingEffortHintLabel.setText("API 未提供思考强度元数据（手动选择即可）");
            thinkingEffortHintLabel.setForeground(new Color(0x666666));
        }
    }

    private JPanel createConfigSubTab_Features() {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBorder(BorderFactory.createEmptyBorder(8, 10, 8, 10));
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(3, 5, 3, 5);
        gbc.anchor = GridBagConstraints.WEST;
        int row = 0;

        // Burp MCP / 知识库（RAG）/ 自定义 MCP 已统一移至「MCP 配置」标签页，集中管理并默认预填示例配置
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2;
        gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        JLabel mcpMovedHint = new JLabel("MCP / 知识库配置已统一移至「MCP 配置」标签页（Burp / RAG / 自定义，默认预填示例）");
        mcpMovedHint.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        mcpMovedHint.setForeground(new Color(0x2a7de1));
        panel.add(mcpMovedHint, gbc);
        row++;

        // 分隔线
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2;
        gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        panel.add(new JSeparator(), gbc);

        // 前置扫描器
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2;
        enablePreScanCheckbox = new JCheckBox("启用前置扫描器（快速规则匹配）", false);
        enablePreScanCheckbox.setToolTipText("<html>AI分析前快速匹配已知漏洞特征（130+条规则，570+个模式）</html>");
        enablePreScanCheckbox.addActionListener(e -> {
            boolean enabled = enablePreScanCheckbox.isSelected();
            if (preScanFilterManager != null) {
                if (enabled) preScanFilterManager.enable(); else preScanFilterManager.disable();
            }
        });
        panel.add(enablePreScanCheckbox, gbc);

        // Python
        // 证据整理 / Loop 模式
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2;
        gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weighty = 0;
        organizerAutoContinueCheckBox = new JCheckBox("启用证据整理与 Loop 模式（完全自动化循环）", true);
        organizerAutoContinueCheckBox.setToolTipText(
                "主动分析每轮结束后，由独立的整理 agent 入图并判断是否继续；关闭后只整理/出报告，不Loop 模式。");
        // 双向同步：这里改了要立即刷主动面板的「Loop 模式」框——否则面板框停在旧状态，
        // 看着开实际关（用户 2026-11-21 反馈的勾选框 bug 根源之一）。
        organizerAutoContinueCheckBox.addActionListener(e -> {
            final boolean selected = organizerAutoContinueCheckBox.isSelected();
            if (host != null) {
                host.forEachActivePanel(p -> p.syncLoopCheckbox(selected));
            }
        });
        panel.add(organizerAutoContinueCheckBox, gbc);

        row++;
        gbc.gridy = row;
        JPanel organizerRoundsPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
        organizerRoundsPanel.add(new JLabel("Loop 模式最大轮次（0 = 不限）:"));
        organizerRoundsSpinner = new JSpinner(new SpinnerNumberModel(0, 0, 999, 1));
        organizerRoundsSpinner.setPreferredSize(new Dimension(70, 25));
        organizerRoundsPanel.add(organizerRoundsSpinner);
        panel.add(organizerRoundsPanel, gbc);

        // 底部填充
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2;
        gbc.weighty = 1.0; gbc.fill = GridBagConstraints.BOTH;
        panel.add(new JLabel(), gbc);

        return panel;
    }

    /**
     * 创建 MCP 配置标签页（独立子标签页，统一管理所有 MCP 端点）。
     * 包含：Burp MCP、知识库（RAG/直接查找）、自定义 MCP 服务器 JSON 配置、
     * 实时验证与错误明细；全部预填默认示例，主动/被动 Agent 共享同一条连接。
     */
    private JPanel createConfigSubTab_Mcp() {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBorder(BorderFactory.createEmptyBorder(8, 10, 8, 10));
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(3, 5, 3, 5);
        gbc.anchor = GridBagConstraints.WEST;
        int row = 0;

        // 总体说明（默认配置提示）
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2;
        gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        JTextArea mcpIntro = new JTextArea(
                "MCP 统一配置（Burp / 知识库 / 自定义端点都在这里管理）：\n" +
                "• 所有端点默认已预填示例配置，直接勾选「启用」+ 保存即可使用。\n" +
                "• 主动与被动扫描共享同一条 MCP 连接，不会重复建连。");
        mcpIntro.setEditable(false);
        mcpIntro.setOpaque(false);
        mcpIntro.setLineWrap(true);
        mcpIntro.setWrapStyleWord(true);
        mcpIntro.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        mcpIntro.setForeground(new Color(0x2a7de1));
        panel.add(mcpIntro, gbc);

        // ---- 分节 1：Burp MCP ----
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2;
        gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        JLabel burpSectionLabel = new JLabel("Burp MCP（Burp 原生 MCP 服务器，默认地址已预填）");
        burpSectionLabel.setFont(burpSectionLabel.getFont().deriveFont(Font.BOLD));
        panel.add(burpSectionLabel, gbc);

        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 1;
        gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(new JLabel("启用:"), gbc);
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        enableMcpCheckBox = new JCheckBox("启用 Burp MCP 工具调用", false);
        enableMcpCheckBox.setToolTipText("默认地址 http://127.0.0.1:9876/（Burp 扩展的 MCP 服务）");
        enableMcpCheckBox.addActionListener(e -> {
            boolean enabled = enableMcpCheckBox.isSelected();
            BurpMcpUrlField.setEnabled(enabled);
            if (burpMcpAuthorizationField != null) {
                burpMcpAuthorizationField.setEnabled(enabled);
            }
            apiClient.setEnableMcp(enabled);
            if (enabled && !BurpMcpUrlField.getText().trim().isEmpty())
                apiClient.setBurpMcpUrl(BurpMcpUrlField.getText().trim());
            if (enabled) {
                apiClient.setBurpMcpAuthorization(burpMcpAuthorizationField.getText().trim());
            }
        });
        panel.add(enableMcpCheckBox, gbc);

        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 1;
        gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(new JLabel("发包工具:"), gbc);
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        enableBurpMcpSendToolsCheckBox = new JCheckBox("允许 agent 使用 http_send_request 等发包工具", false);
        enableBurpMcpSendToolsCheckBox.setToolTipText(
                "<html>默认<b>不勾选 = 屏蔽</b>：http_send_request / http_send_requests_parallel / http_race<br>"
                        + "等 Burp MCP 发包工具经常 60 秒超时挂死。屏蔽后 agent 改用 curl_send_request<br>"
                        + "或 execute+curl 等可靠通道发请求（日志与 Repeater 等只读工具不受影响）。</html>");
        enableBurpMcpSendToolsCheckBox.addActionListener(e -> {
            apiClient.setEnableBurpMcpSendTools(enableBurpMcpSendToolsCheckBox.isSelected());
        });
        panel.add(enableBurpMcpSendToolsCheckBox, gbc);

        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(new JLabel("MCP 地址:"), gbc);
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        BurpMcpUrlField = new JTextField("http://127.0.0.1:9876/", 30);
        BurpMcpUrlField.setEnabled(false);
        BurpMcpUrlField.getDocument().addDocumentListener(new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e) { syncBurpMcpUrl(); }
            @Override public void removeUpdate(DocumentEvent e) { syncBurpMcpUrl(); }
            @Override public void changedUpdate(DocumentEvent e) { syncBurpMcpUrl(); }
            private void syncBurpMcpUrl() {
                if (enableMcpCheckBox.isSelected() && !BurpMcpUrlField.getText().trim().isEmpty())
                    apiClient.setBurpMcpUrl(BurpMcpUrlField.getText().trim());
            }
        });
        panel.add(BurpMcpUrlField, gbc);

        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(new JLabel("Authorization:"), gbc);
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        burpMcpAuthorizationField = new JTextField("", 30);
        burpMcpAuthorizationField.setEnabled(false);
        burpMcpAuthorizationField.setToolTipText("可选，示例：Bearer your-token 或其他网关要求的 Authorization 值");
        burpMcpAuthorizationField.getDocument().addDocumentListener(new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e) { sync(); }
            @Override public void removeUpdate(DocumentEvent e) { sync(); }
            @Override public void changedUpdate(DocumentEvent e) { sync(); }
            private void sync() {
                if (enableMcpCheckBox.isSelected()) {
                    apiClient.setBurpMcpAuthorization(burpMcpAuthorizationField.getText().trim());
                }
            }
        });
        panel.add(burpMcpAuthorizationField, gbc);

        // ---- 分节 2：知识库（RAG MCP / 直接查找 / 文档路径） ----
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2;
        gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        JLabel kbSectionLabel = new JLabel("知识库（RAG MCP 语义检索 / 直接查找本地文档）");
        kbSectionLabel.setFont(kbSectionLabel.getFont().deriveFont(Font.BOLD));
        panel.add(kbSectionLabel, gbc);

        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 1;
        gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(new JLabel("启用:"), gbc);
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        JPanel knowledgeBasePanel = new JPanel();
        knowledgeBasePanel.setLayout(new BoxLayout(knowledgeBasePanel, BoxLayout.X_AXIS));
        enableRagMcpCheckBox = new JCheckBox("RAG MCP（语义检索）", false);
        enableRagMcpCheckBox.addActionListener(e -> {
            boolean enabled = enableRagMcpCheckBox.isSelected();
            ragMcpDocumentsPathField.setEnabled(enabled || enableFileSystemAccessCheckBox.isSelected());
            apiClient.setEnableRagMcp(enabled);
            if (enabled && !ragMcpDocumentsPathField.getText().trim().isEmpty())
                apiClient.setRagMcpDocumentsPath(ragMcpDocumentsPathField.getText().trim());
        });
        knowledgeBasePanel.add(enableRagMcpCheckBox);
        knowledgeBasePanel.add(Box.createHorizontalStrut(10));
        enableFileSystemAccessCheckBox = new JCheckBox("直接查找（文件浏览）", false);
        enableFileSystemAccessCheckBox.addActionListener(e -> {
            boolean enabled = enableFileSystemAccessCheckBox.isSelected();
            ragMcpDocumentsPathField.setEnabled(enabled || enableRagMcpCheckBox.isSelected());
            apiClient.setEnableFileSystemAccess(enabled);
            if (enabled && !ragMcpDocumentsPathField.getText().trim().isEmpty())
                apiClient.setRagMcpDocumentsPath(ragMcpDocumentsPathField.getText().trim());
        });
        knowledgeBasePanel.add(enableFileSystemAccessCheckBox);
        panel.add(knowledgeBasePanel, gbc);

        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.fill = GridBagConstraints.NONE; gbc.weightx = 0;
        panel.add(new JLabel("文档路径:"), gbc);
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        ragMcpDocumentsPathField = new JTextField("", 30);
        ragMcpDocumentsPathField.setEnabled(true);
        ragMcpDocumentsPathField.setEditable(false);
        ragMcpDocumentsPathField.setToolTipText("知识库文档目录（默认位于工作区 /rag 下，随工作区自动派生）");
        panel.add(ragMcpDocumentsPathField, gbc);

        // 分隔线
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2;
        gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        panel.add(new JSeparator(), gbc);

        // ---- 分节 3：自定义 MCP 服务器 ----
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2;
        gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        JLabel customSectionLabel = new JLabel("自定义 MCP 服务器（默认预填示例模板，可一键恢复）");
        customSectionLabel.setFont(customSectionLabel.getFont().deriveFont(Font.BOLD));
        panel.add(customSectionLabel, gbc);

        // 总开关
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2;
        gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        enableCustomMcpCheckBox = new JCheckBox("启用自定义 MCP 服务器", false);
        enableCustomMcpCheckBox.setToolTipText("控制下方 JSON 配置是否生效；关闭后已保存的配置仍会保留，但运行时不会加载。");
        enableCustomMcpCheckBox.addActionListener(e -> {
            boolean enabled = enableCustomMcpCheckBox.isSelected();
            if (customMcpConfigArea != null) customMcpConfigArea.setEnabled(enabled);
            String json = enabled && customMcpConfigArea != null ? customMcpConfigArea.getText() : "";
            apiClient.setCustomMcpConfigJson(json);
            if (passiveScanManager != null && passiveScanManager.getApiClient() != null) {
                passiveScanManager.getApiClient().setCustomMcpConfigJson(json);
            }
            validateCustomMcpConfig();
        });
        panel.add(enableCustomMcpCheckBox, gbc);

        // 自定义 MCP 服务器配置 JSON
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2;
        gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0; gbc.weighty = 0;
        JLabel customMcpLabel = new JLabel("自定义 MCP 服务器配置（JSON 数组，或单个服务器对象）：");
        customMcpLabel.setFont(customMcpLabel.getFont().deriveFont(Font.BOLD));
        panel.add(customMcpLabel, gbc);

        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2;
        gbc.fill = GridBagConstraints.BOTH; gbc.weightx = 1.0; gbc.weighty = 1.0;
        customMcpConfigArea = new JTextArea(12, 70);
        customMcpConfigArea.setFont(new Font("Consolas", Font.PLAIN, 12));
        customMcpConfigArea.setLineWrap(true);
        customMcpConfigArea.setWrapStyleWord(true);
        customMcpConfigArea.setEnabled(false);
        customMcpConfigArea.setToolTipText("""
                支持 JSON 数组，或直接粘贴单个服务器对象。
                每个对象支持：
                name, enabled, type(sse|streamableHttp|stdio|websocket),
                url, headers(对象，如 {"Authorization": "Bearer xxx"}),
                authorization(字符串，等价写法), command(数组), env(对象), toolWhitelist(数组)
                示例会显示默认配置。""");
        customMcpConfigArea.setText(com.ai.analyzer.agent.mcpclient.CustomMcpConfigParser.defaultConfigJson());
        customMcpConfigArea.getDocument().addDocumentListener(new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent e) { validateCustomMcpConfig(); }
            @Override public void removeUpdate(DocumentEvent e) { validateCustomMcpConfig(); }
            @Override public void changedUpdate(DocumentEvent e) { validateCustomMcpConfig(); }
        });
        JScrollPane customMcpScroll = new JScrollPane(customMcpConfigArea);
        panel.add(customMcpScroll, gbc);

        // 状态 + 统计
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2;
        gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0; gbc.weighty = 0;
        customMcpStatusLabel = new JLabel("状态：未验证");
        customMcpStatusLabel.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        customMcpStatusLabel.setForeground(UIManager.getColor("Label.disabledForeground"));
        panel.add(customMcpStatusLabel, gbc);

        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2;
        gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0; gbc.weighty = 0;
        customMcpSummaryLabel = new JLabel("");
        customMcpSummaryLabel.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        customMcpSummaryLabel.setForeground(UIManager.getColor("Label.disabledForeground"));
        panel.add(customMcpSummaryLabel, gbc);

        // 按钮
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2;
        gbc.fill = GridBagConstraints.NONE; gbc.anchor = GridBagConstraints.EAST;
        JPanel customMcpButtonPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        JButton validateCustomMcpButton = new JButton("验证配置");
        JButton restoreCustomMcpButton = new JButton("恢复默认模板");
        validateCustomMcpButton.addActionListener(e -> {
            validateCustomMcpConfig();
            testCustomMcpConnections();
        });
        restoreCustomMcpButton.addActionListener(e -> customMcpConfigArea.setText(
                com.ai.analyzer.agent.mcpclient.CustomMcpConfigParser.defaultConfigJson()));
        customMcpButtonPanel.add(validateCustomMcpButton);
        customMcpButtonPanel.add(restoreCustomMcpButton);
        panel.add(customMcpButtonPanel, gbc);

        // 说明
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2;
        gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0; gbc.weighty = 0;
        JTextArea customMcpHint = new JTextArea(
                "说明:\n" +
                "• 自定义 MCP 配置与 Burp/RAG/Chrome MCP 开关互不冲突，可同时启用。\n" +
                "• 通过自定义配置可接入其他 MCP Server（如 Fetch、Browser、PDF 解析等）。\n" +
                "• 每项必须包含 name 和 type；url 用于 streamableHttp / sse / websocket，command 用于 stdio。\n" +
                "• toolWhitelist 留空表示不限制工具；填写后仅暴露指定工具给 AI。\n" +
                "• 关闭「启用自定义 MCP」后，配置将保留但不会生效。");
        customMcpHint.setEditable(false);
        customMcpHint.setOpaque(false);
        customMcpHint.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        customMcpHint.setForeground(UIManager.getColor("Label.disabledForeground"));
        customMcpHint.setBorder(BorderFactory.createEmptyBorder(8, 0, 0, 0));
        panel.add(customMcpHint, gbc);

        return panel;
    }

    private int countEnabledCustomMcpConfigs() {
        return com.ai.analyzer.util.McpConfigValidator.countEnabledCustomMcpConfigs(
                customMcpConfigArea != null ? customMcpConfigArea.getText() : "");
    }

    private void validateCustomMcpConfig() {
        boolean masterSwitchOn = enableCustomMcpCheckBox != null && enableCustomMcpCheckBox.isSelected();
        com.ai.analyzer.util.McpConfigValidator.McpConfigValidationResult result =
                com.ai.analyzer.util.McpConfigValidator.validate(
                        customMcpConfigArea != null ? customMcpConfigArea.getText() : "",
                        masterSwitchOn,
                        UIManager.getColor("Label.disabledForeground"));
        if (customMcpStatusLabel != null) {
            customMcpStatusLabel.setText(result.getStatusText());
            customMcpStatusLabel.setForeground(result.getStatusColor());
        }
        if (customMcpSummaryLabel != null) {
            customMcpSummaryLabel.setText(result.getSummaryText());
            customMcpSummaryLabel.setForeground(result.isSuccess() ? new Color(34, 139, 34) : Color.RED);
        }
    }

    /**
     * 对配置文件中每个已启用且格式合法的自定义 MCP 服务器做实际连通测试
     * （解析配置 → 逐个建立连接并完成 initialize 握手），在后台线程执行避免 UI 卡死。
     * 结果汇总显示在状态/摘要标签上。
     */
    private void testCustomMcpConnections() {
        if (customMcpConfigArea == null) return;
        final String json = customMcpConfigArea.getText();
        final java.util.List<com.ai.analyzer.agent.mcpclient.CustomMcpConfig> configs;
        try {
            configs = com.ai.analyzer.agent.mcpclient.CustomMcpConfigParser.parse(json);
        } catch (Exception e) {
            if (customMcpStatusLabel != null) {
                customMcpStatusLabel.setText("状态：JSON 解析失败，无法测试连通性");
                customMcpStatusLabel.setForeground(Color.RED);
            }
            return;
        }

        final java.util.List<com.ai.analyzer.agent.mcpclient.CustomMcpConfig> targets = new ArrayList<>();
        for (com.ai.analyzer.agent.mcpclient.CustomMcpConfig config : configs) {
            if (config.isEnabled() && config.isValid()) {
                targets.add(config);
            }
        }
        if (targets.isEmpty()) {
            if (customMcpStatusLabel != null) {
                customMcpStatusLabel.setText("状态：没有可测试的已启用配置（请先填写并启用服务器）");
                customMcpStatusLabel.setForeground(Color.RED);
            }
            return;
        }

        if (customMcpStatusLabel != null) {
            customMcpStatusLabel.setText("状态：正在测试 " + targets.size() + " 个服务器连通性...");
            customMcpStatusLabel.setForeground(new Color(255, 140, 0));
        }

        final javax.swing.SwingWorker<Void, String> worker = new javax.swing.SwingWorker<>() {
            @Override
            protected Void doInBackground() {
                for (com.ai.analyzer.agent.mcpclient.CustomMcpConfig config : targets) {
                    publish(config.getName() + "\u0000" + com.ai.analyzer.agent.mcpclient.AgentScopeMcpManager.testConnection(config));
                }
                return null;
            }

            @Override
            protected void process(java.util.List<String> chunks) {
                StringBuilder ok = new StringBuilder();
                StringBuilder fail = new StringBuilder();
                int okCount = 0;
                int failCount = 0;
                for (String chunk : chunks) {
                    int sep = chunk.indexOf('\u0000');
                    String name = sep >= 0 ? chunk.substring(0, sep) : "?";
                    String detail = sep >= 0 ? chunk.substring(sep + 1) : chunk;
                    if (detail.isEmpty()) {
                        okCount++;
                        ok.append(name).append("、");
                    } else {
                        failCount++;
                        fail.append(name).append("：").append(detail).append("\n");
                    }
                }
                if (customMcpStatusLabel != null) {
                    if (failCount == 0) {
                        customMcpStatusLabel.setText("状态：连通性测试通过 " + okCount + " 项");
                        customMcpStatusLabel.setForeground(new Color(34, 139, 34));
                    } else if (okCount == 0) {
                        customMcpStatusLabel.setText("状态：全部 " + failCount + " 项连接失败");
                        customMcpStatusLabel.setForeground(Color.RED);
                    } else {
                        customMcpStatusLabel.setText("状态：" + okCount + " 项正常，" + failCount + " 项失败");
                        customMcpStatusLabel.setForeground(new Color(255, 140, 0));
                    }
                }
                if (customMcpSummaryLabel != null) {
                    String text = "";
                    if (okCount > 0) {
                        text += "✓ " + ok.substring(0, ok.length() - 1) + "\n";
                    }
                    if (failCount > 0) {
                        text += "✗ " + fail.substring(0, fail.length() - 1);
                    }
                    customMcpSummaryLabel.setText(text);
                    customMcpSummaryLabel.setToolTipText(text);
                }
            }

            @Override
            protected void done() {
                if (isCancelled()) return;
            }
        };
        worker.execute();
    }

    private boolean confirmSaveWithInvalidMcpConfig() {
        boolean masterSwitchOn = enableCustomMcpCheckBox != null && enableCustomMcpCheckBox.isSelected();
        com.ai.analyzer.util.McpConfigValidator.McpConfigValidationResult result =
                com.ai.analyzer.util.McpConfigValidator.validate(
                        customMcpConfigArea != null ? customMcpConfigArea.getText() : "",
                        masterSwitchOn,
                        UIManager.getColor("Label.disabledForeground"));
        if (result.isSuccess()) return true;
        int choice = JOptionPane.showConfirmDialog(null,
                "自定义 MCP 配置校验未通过，保存后该配置不会生效。\n\n"
                        + result.getSummaryText() + "\n\n是否仍要继续保存？",
                " MCP 配置校验失败",
                JOptionPane.YES_NO_OPTION,
                JOptionPane.WARNING_MESSAGE);
        return choice == JOptionPane.YES_OPTION;
    }

    private JPanel createConfigSubTab_Search() {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBorder(BorderFactory.createEmptyBorder(8, 10, 8, 10));
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(4, 5, 4, 5);
        gbc.anchor = GridBagConstraints.WEST;

        int row = 0;

        // 搜索总开关（统一管理入口）
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2; gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        enableSearchCheckBox = new JCheckBox("启用网络搜索", false);
        enableSearchCheckBox.setToolTipText("统一控制是否允许 AI 使用联网搜索能力");
        enableSearchCheckBox.addActionListener(e -> apiClient.setEnableSearch(enableSearchCheckBox.isSelected()));
        panel.add(enableSearchCheckBox, gbc);

        row++;

        // 搜索方式
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 1; gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0;
        panel.add(new JLabel("搜索方式:"), gbc);
        searchModeComboBox = new JComboBox<>(new String[]{
                "模型内置搜索 (仅DashScope)",
                "Tavily搜索引擎 (所有模型)",
                "Google Custom Search (所有模型)",
                "DuckDuckGo (所有模型)",
        });
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        panel.add(searchModeComboBox, gbc);

        row++;

        // Tavily API Key
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 1; gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0;
        panel.add(new JLabel("Tavily API Key:"), gbc);
        tavilyApiKeyField = new JTextField(40);
        tavilyApiKeyField.setToolTipText("Tavily API Key (从 https://tavily.com 获取)");
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        panel.add(tavilyApiKeyField, gbc);

        row++;

        // Tavily Base URL
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 1; gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0;
        panel.add(new JLabel("Tavily Base URL:"), gbc);
        tavilyBaseUrlField = new JTextField(40);
        tavilyBaseUrlField.setText("https://api.tavily.com/search");
        tavilyBaseUrlField.setToolTipText("Tavily API 代理地址 (留空使用默认 https://api.tavily.com/search)");
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        panel.add(tavilyBaseUrlField, gbc);

        row++;

        // Google API Key
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 1; gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0;
        panel.add(new JLabel("Google API Key:"), gbc);
        googleApiKeyField = new JTextField(40);
        googleApiKeyField.setToolTipText("Google Custom Search API Key (从 Google Cloud Console 获取)");
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        panel.add(googleApiKeyField, gbc);

        row++;

        // Google CSI (Custom Search Engine ID)
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 1; gbc.fill = GridBagConstraints.NONE;
        gbc.weightx = 0;
        panel.add(new JLabel("Google CSE ID:"), gbc);
        googleCsiField = new JTextField(40);
        googleCsiField.setToolTipText("Google 可编程搜索引擎 ID (从 https://programmablesearchengine.google.com 创建)");
        gbc.gridx = 1; gbc.fill = GridBagConstraints.HORIZONTAL; gbc.weightx = 1.0;
        panel.add(googleCsiField, gbc);

        row++;

        // 说明
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2; gbc.fill = GridBagConstraints.HORIZONTAL;
        gbc.weightx = 1.0;
        JTextArea hint = new JTextArea(
                "说明:\n" +
                "• 模型内置搜索: 通过模型参数 enableSearch 实现，仅 DashScope (通义千问) 支持\n" +
                "• Tavily搜索引擎: 通过 WebSearchTools 工具实现，所有模型均可使用\n" +
                "  - Tavily 提供免费 API Key (每月1000次请求)，默认接口: https://api.tavily.com/search，注册地址: https://tavily.com\n" +
                "• Google Custom Search: 通过 Google Programmable Search Engine 实现\n" +
                "  - 需要 Google Cloud API Key + 自定义搜索引擎 ID (CSE ID)\n" +
                "  - 免费额度每天100次请求，创建地址: https://programmablesearchengine.google.com\n" +
                "• DuckDuckGo: 免费搜索引擎，无需 API Key，通过 HTML 解析获取结果\n" +
                "  - 无请求次数限制，但速度可能较慢，且可能受到反爬虫限制\n" +
                "• 本页的「启用网络搜索」统一控制是否启用搜索，此处同时配置搜索的实现方式");
        hint.setEditable(false);
        hint.setOpaque(false);
        hint.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        hint.setForeground(UIManager.getColor("Label.disabledForeground"));
        hint.setBorder(BorderFactory.createEmptyBorder(8, 0, 0, 0));
        panel.add(hint, gbc);

        Runnable updateSearchFieldState = () -> {
            int idx = searchModeComboBox.getSelectedIndex();
            boolean isTavily = idx == 1;
            boolean isGoogle = idx == 2;
            tavilyApiKeyField.setEnabled(isTavily);
            tavilyBaseUrlField.setEnabled(isTavily);
            googleApiKeyField.setEnabled(isGoogle);
            googleCsiField.setEnabled(isGoogle);
        };
        searchModeComboBox.addActionListener(e -> updateSearchFieldState.run());
        tavilyApiKeyField.setEnabled(false);
        tavilyBaseUrlField.setEnabled(false);
        googleApiKeyField.setEnabled(false);
        googleCsiField.setEnabled(false);

        // 底部填充
        row++;
        gbc.gridx = 0; gbc.gridy = row; gbc.gridwidth = 2;
        gbc.weighty = 1.0; gbc.fill = GridBagConstraints.BOTH;
        panel.add(new JLabel(), gbc);

        return panel;
    }

    private JPanel createConfigSubTab_Prompts() {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBorder(BorderFactory.createEmptyBorder(6, 8, 6, 8));
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(3, 3, 3, 3);
        gbc.fill = GridBagConstraints.BOTH;

        // 主动模式提示词
        gbc.gridx = 0; gbc.gridy = 0; gbc.weightx = 1.0; gbc.weighty = 0;
        gbc.fill = GridBagConstraints.HORIZONTAL;
        JLabel activeLabel = new JLabel("主动模式系统提示词（用于手动分析 / 聊天）:");
        activeLabel.setFont(activeLabel.getFont().deriveFont(Font.BOLD));
        panel.add(activeLabel, gbc);

        gbc.gridy = 1; gbc.weighty = 0.5; gbc.fill = GridBagConstraints.BOTH;
        activeSystemPromptArea = new JTextArea(com.ai.analyzer.core.SystemPromptBuilder.getDefaultBasePrompt());
        activeSystemPromptArea.setLineWrap(true);
        activeSystemPromptArea.setWrapStyleWord(true);
        activeSystemPromptArea.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        JScrollPane activeScroll = new JScrollPane(activeSystemPromptArea);
        panel.add(activeScroll, gbc);

        // 被动扫描提示词
        gbc.gridy = 2; gbc.weighty = 0; gbc.fill = GridBagConstraints.HORIZONTAL;
        JLabel passiveLabel = new JLabel("被动扫描系统提示词（用于自动被动扫描）:");
        passiveLabel.setFont(passiveLabel.getFont().deriveFont(Font.BOLD));
        panel.add(passiveLabel, gbc);

        gbc.gridy = 3; gbc.weighty = 0.5; gbc.fill = GridBagConstraints.BOTH;
        passiveSystemPromptArea = new JTextArea(com.ai.analyzer.scan.pscan.SystemPromptBuilder.getDefaultBasePrompt());
        passiveSystemPromptArea.setLineWrap(true);
        passiveSystemPromptArea.setWrapStyleWord(true);
        passiveSystemPromptArea.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        JScrollPane passiveScroll = new JScrollPane(passiveSystemPromptArea);
        panel.add(passiveScroll, gbc);

        // 恢复默认按钮
        gbc.gridy = 4; gbc.weighty = 0; gbc.fill = GridBagConstraints.NONE;
        gbc.anchor = GridBagConstraints.EAST;
        JButton resetPromptButton = new JButton("恢复默认提示词");
        resetPromptButton.addActionListener(e -> {
            activeSystemPromptArea.setText(com.ai.analyzer.core.SystemPromptBuilder.getDefaultBasePrompt());
            passiveSystemPromptArea.setText(com.ai.analyzer.scan.pscan.SystemPromptBuilder.getDefaultBasePrompt());
        });
        panel.add(resetPromptButton, gbc);

        return panel;
    }

    private JPanel createConfigSubTab_Filters() {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBorder(BorderFactory.createEmptyBorder(6, 8, 6, 8));
        GridBagConstraints gbc = new GridBagConstraints();
        gbc.insets = new Insets(3, 3, 3, 3);
        gbc.fill = GridBagConstraints.BOTH;
        gbc.gridx = 0; gbc.weightx = 1.0;

        // 静态资源跳过扩展名
        gbc.gridy = 0; gbc.weighty = 0; gbc.fill = GridBagConstraints.HORIZONTAL;
        JLabel extLabel = new JLabel("跳过的静态资源扩展名（逗号分隔，留空使用默认）:");
        extLabel.setFont(extLabel.getFont().deriveFont(Font.BOLD));
        panel.add(extLabel, gbc);

        gbc.gridy = 1; gbc.weighty = 0.4; gbc.fill = GridBagConstraints.BOTH;
        passiveScanSkipExtensionsArea = new JTextArea(PassiveScanTask.getDefaultSkipExtensionsText());
        passiveScanSkipExtensionsArea.setLineWrap(true);
        passiveScanSkipExtensionsArea.setWrapStyleWord(true);
        passiveScanSkipExtensionsArea.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        passiveScanSkipExtensionsArea.setToolTipText("逗号或空格分隔，如：.js, .css, .png, .jpg");
        JScrollPane extScroll = new JScrollPane(passiveScanSkipExtensionsArea);
        panel.add(extScroll, gbc);

        // 域名白名单
        gbc.gridy = 2; gbc.weighty = 0; gbc.fill = GridBagConstraints.HORIZONTAL;
        JLabel whitelistLabel = new JLabel("被动扫描域名白名单（每行一个，留空=全部；非空时只扫描匹配的主机，优先于黑名单）:");
        whitelistLabel.setFont(whitelistLabel.getFont().deriveFont(Font.BOLD));
        panel.add(whitelistLabel, gbc);

        gbc.gridy = 3; gbc.weighty = 0.35; gbc.fill = GridBagConstraints.BOTH;
        passiveScanDomainWhitelistArea = new JTextArea(4, 40);
        passiveScanDomainWhitelistArea.setLineWrap(true);
        passiveScanDomainWhitelistArea.setWrapStyleWord(true);
        passiveScanDomainWhitelistArea.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        passiveScanDomainWhitelistArea.setToolTipText("每行一个域名模式，# 开头为注释。如：\n*.example.com\nexample.com\n也可直接粘贴 URL");
        JScrollPane whitelistScroll = new JScrollPane(passiveScanDomainWhitelistArea);
        panel.add(whitelistScroll, gbc);

        // 域名黑名单
        gbc.gridy = 4; gbc.weighty = 0; gbc.fill = GridBagConstraints.HORIZONTAL;
        JLabel domainLabel = new JLabel("被动扫描域名黑名单（每行一个，支持通配符如 *.google.com）:");
        domainLabel.setFont(domainLabel.getFont().deriveFont(Font.BOLD));
        panel.add(domainLabel, gbc);

        gbc.gridy = 5; gbc.weighty = 0.4; gbc.fill = GridBagConstraints.BOTH;
        passiveScanDomainBlacklistArea = new JTextArea(PassiveScanTask.getDefaultDomainBlacklistText());
        passiveScanDomainBlacklistArea.setLineWrap(true);
        passiveScanDomainBlacklistArea.setWrapStyleWord(true);
        passiveScanDomainBlacklistArea.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        passiveScanDomainBlacklistArea.setToolTipText("每行一个域名模式，# 开头为注释。如：\n*.google.com\n*.gstatic.com\nfonts.googleapis.com");
        JScrollPane domainScroll = new JScrollPane(passiveScanDomainBlacklistArea);
        panel.add(domainScroll, gbc);

        // 恢复默认 + 立即应用
        gbc.gridy = 6; gbc.weighty = 0; gbc.fill = GridBagConstraints.NONE;
        gbc.anchor = GridBagConstraints.EAST;
        JPanel btnPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        JButton resetFiltersButton = new JButton("恢复默认过滤配置");
        resetFiltersButton.setToolTipText("扩展名与域名黑名单恢复为内置默认值（白名单清空）");
        resetFiltersButton.addActionListener(e -> {
            passiveScanSkipExtensionsArea.setText(PassiveScanTask.getDefaultSkipExtensionsText());
            passiveScanDomainBlacklistArea.setText(PassiveScanTask.getDefaultDomainBlacklistText());
            passiveScanDomainWhitelistArea.setText("");
        });
        JButton applyFiltersButton = new JButton("立即应用过滤规则");
        applyFiltersButton.addActionListener(e -> applyPassiveScanFilters());
        btnPanel.add(resetFiltersButton);
        btnPanel.add(applyFiltersButton);
        panel.add(btnPanel, gbc);

        // 说明
        gbc.gridy = 7; gbc.weighty = 0.2; gbc.fill = GridBagConstraints.BOTH;
        gbc.anchor = GridBagConstraints.NORTHWEST;
        JTextArea hint = new JTextArea(
            "说明：\n" +
            "• 扩展名列表用于过滤被动扫描中的静态资源请求（如图片、字体、脚本等）；填写后会【完全替换】默认的扩展名与路径规则，留空恢复默认\n" +
            "• 以 / 开头且以 / 结尾的条目按路径匹配（如 /images/），只匹配 URL 的 path，不受 query 影响\n" +
            "• 域名白名单非空时，只有匹配的主机才会被扫描；黑名单在其后生效\n" +
            "• 域名规则支持通配符 * 和 ?，也可直接粘贴 URL，每行一条，# 开头为注释\n" +
            "• 流量来源（Proxy/Repeater/Scanner-Crawler 等）在「请求分析」页的被动扫描设置条里勾选\n" +
            "• 修改后需点击「立即应用」或「保存设置」后生效");
        hint.setEditable(false);
        hint.setOpaque(false);
        hint.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
        hint.setForeground(Color.GRAY);
        panel.add(hint, gbc);

        return panel;
    }

    public void applyPassiveScanFilters() {
        String extText = passiveScanSkipExtensionsArea.getText().trim();
        String defaultText = PassiveScanTask.getDefaultSkipExtensionsText();
        PassiveScanTask.setCustomSkipExtensions(extText.equals(defaultText) ? null : extText);
        PassiveScanTask.setDomainBlacklist(passiveScanDomainBlacklistArea.getText());
        PassiveScanTask.setDomainWhitelist(
                passiveScanDomainWhitelistArea != null ? passiveScanDomainWhitelistArea.getText() : "");
        api.logging().logToOutput("[PassiveScan] 过滤规则已应用");
    }

    private void browseWorkplaceDirectory() {
        JFileChooser fileChooser = new JFileChooser();
        fileChooser.setFileSelectionMode(JFileChooser.DIRECTORIES_ONLY);
        fileChooser.setDialogTitle("选择 Workplace 目录");

        String currentPath = workplaceDirectoryField != null ? workplaceDirectoryField.getText().trim() : "";
        if (!currentPath.isEmpty()) {
            File currentDir = new File(currentPath);
            if (currentDir.exists()) {
                fileChooser.setCurrentDirectory(currentDir);
            }
        }

        int result = fileChooser.showOpenDialog(null);
        if (result == JFileChooser.APPROVE_OPTION) {
            String selectedPath = fileChooser.getSelectedFile().getAbsolutePath();
            workplaceDirectoryField.setText(selectedPath);
            applyWorkplaceToDerivedPaths(true, true);
        }
    }

    private void openWorkplaceRootDirectory() {
        if (workplaceDirectoryField == null) return;
        String workplace = workplaceDirectoryField.getText() != null ? workplaceDirectoryField.getText().trim() : "";
        if (workplace.isEmpty()) {
            JOptionPane.showMessageDialog(null, "请先设置 Workplace 目录", "提示", JOptionPane.WARNING_MESSAGE);
            return;
        }
        File dir = new File(workplace);
        if (!dir.exists() && !dir.mkdirs()) {
            JOptionPane.showMessageDialog(null, "创建目录失败: " + dir.getAbsolutePath(), "错误", JOptionPane.ERROR_MESSAGE);
            return;
        }
        try {
            if (Desktop.isDesktopSupported()) {
                Desktop.getDesktop().open(dir);
            } else {
                JOptionPane.showMessageDialog(null, "当前环境不支持打开文件管理器: " + dir.getAbsolutePath(), "提示", JOptionPane.INFORMATION_MESSAGE);
            }
        } catch (Exception e) {
            JOptionPane.showMessageDialog(null, "打开目录失败: " + e.getMessage(), "错误", JOptionPane.ERROR_MESSAGE);
        }
    }

    private void applyWorkplaceToDerivedPaths(boolean pushToClients, boolean createDirs) {
        if (workplaceDirectoryField == null) return;
        String workplace = workplaceDirectoryField.getText() != null ? workplaceDirectoryField.getText().trim() : "";
        if (workplace.isEmpty()) {
            // 清空即回落到默认位置：否则界面显示为空，实际仍在用旧目录
            if (pushToClients && lastAppliedWorkplace != null) {
                lastAppliedWorkplace = null;
                apiClient.setWorkplaceDirectoryPath("");
                if (host != null) host.onWorkplaceRootChanged(null);
            }
            return;
        }

        File workplaceDir = new File(workplace);
        File ragDir = new File(workplaceDir, "rag");
        File pythonDir = new File(workplaceDir, "python-workdir");
        File cacheDir = new File(workplaceDir, ".cache");
        File skillsDir = new File(workplaceDir, "skills");

        if (createDirs) {
            if (!workplaceDir.exists()) workplaceDir.mkdirs();
            if (!ragDir.exists()) ragDir.mkdirs();
            if (!pythonDir.exists()) pythonDir.mkdirs();
            if (!cacheDir.exists()) cacheDir.mkdirs();
            if (!skillsDir.exists()) skillsDir.mkdirs();
        }

        if (ragMcpDocumentsPathField != null) {
            ragMcpDocumentsPathField.setText(ragDir.getAbsolutePath());
        }
        if (skillsDirectoryField != null) {
            skillsDirectoryField.setText(skillsDir.getAbsolutePath());
        }

        if (pushToClients && !workplaceDir.getAbsolutePath().equals(lastAppliedWorkplace)) {
            lastAppliedWorkplace = workplaceDir.getAbsolutePath();
            apiClient.setWorkplaceDirectoryPath(workplaceDir.getAbsolutePath());
            apiClient.setRagMcpDocumentsPath(ragDir.getAbsolutePath());
            apiClient.setSkillsDirectoryPath(skillsDir.getAbsolutePath());
            if (sidebarApiClient != null) {
                sidebarApiClient.setWorkplaceDirectoryPath(workplaceDir.getAbsolutePath());
                sidebarApiClient.setRagMcpDocumentsPath(ragDir.getAbsolutePath());
                sidebarApiClient.setSkillsDirectoryPath(skillsDir.getAbsolutePath());
            }
            if (organizerApiClient != null) {
                organizerApiClient.setWorkplaceDirectoryPath(workplaceDir.getAbsolutePath());
                organizerApiClient.setRagMcpDocumentsPath(ragDir.getAbsolutePath());
                organizerApiClient.setSkillsDirectoryPath(skillsDir.getAbsolutePath());
            }
            com.ai.analyzer.util.MessageCollectionStore.setWorkplaceDirectory(workplaceDir.getAbsolutePath());
            if (passiveScanManager != null && passiveScanManager.getApiClient() != null) {
                passiveScanManager.getApiClient().setWorkplaceDirectoryPath(workplaceDir.getAbsolutePath());
                passiveScanManager.getApiClient().setRagMcpDocumentsPath(ragDir.getAbsolutePath());
                passiveScanManager.getApiClient().setSkillsDirectoryPath(skillsDir.getAbsolutePath());
            }
            if (host != null) {
                host.onWorkplaceRootChanged(workplaceDir.getAbsolutePath());
            }
        }
    }

    /** 上次已推送的工作区，避免失焦/回车重复触发重建。 */
    private String lastAppliedWorkplace;

    /** 主动与侧栏拆成两个 agent 后，把主客户端的配置以快照形式推给侧栏/整理实例。 */
    private void syncApiConfigToSidebar() {
        com.ai.analyzer.core.AgentConnectionConfig snapshot =
                com.ai.analyzer.core.AgentConnectionConfig.from(apiClient.getConfig());
        if (sidebarApiClient != null && sidebarApiClient != apiClient) {
            sidebarApiClient.applySnapshot(snapshot);
            if (preScanFilterManager != null) {
                sidebarApiClient.setPreScanFilterManager(preScanFilterManager);
            }
        }
        if (organizerApiClient != null && organizerApiClient != apiClient) {
            organizerApiClient.applySnapshot(snapshot);
            if (preScanFilterManager != null) {
                organizerApiClient.setPreScanFilterManager(preScanFilterManager);
            }
        }
        // 多会话并行：所有打开会话的 ACTIVE/ORGANIZER 客户端都要跟上同一份配置
        for (AgentApiClient client : extraAgentClients()) {
            if (client == null || client == apiClient || client == sidebarApiClient
                    || client == organizerApiClient) {
                continue;
            }
            client.applySnapshot(snapshot);
            if (preScanFilterManager != null) {
                client.setPreScanFilterManager(preScanFilterManager);
            }
        }
    }

    private java.util.List<AgentApiClient> extraAgentClients() {
        try {
            java.util.List<AgentApiClient> list = host != null ? host.extraAgentClients() : null;
            return list != null ? list : java.util.List.of();
        } catch (Exception e) {
            return java.util.List.of();
        }
    }

    private void syncApiConfigToPassiveScan() {
        syncApiConfigToSidebar();
        if (passiveScanManager != null && passiveScanManager.getApiClient() != null) {
            com.ai.analyzer.core.AgentConnectionConfig snapshot =
                    com.ai.analyzer.core.AgentConnectionConfig.from(apiClient.getConfig());
            passiveScanManager.getApiClient().applySnapshot(snapshot);
            if (preScanFilterManager != null) {
                passiveScanManager.getApiClient().setPreScanFilterManager(preScanFilterManager);
                apiClient.setPreScanFilterManager(preScanFilterManager);
                api.logging().logToOutput("[AIAnalyzerTab] 已将前置扫描管理器同步到主动/被动扫描客户端");
            }
            api.logging().logToOutput("[AIAnalyzerTab] 已同步所有配置到被动扫描客户端");
        }
    }

    private long parseTokenBudget(String text) {
        if (text == null) return 0;
        String s = text.trim().toUpperCase().replace(",", "").replace("_", "");
        if (s.isEmpty()) return 0;
        double multiplier = 1;
        if (s.endsWith("K")) {
            multiplier = 1_000;
            s = s.substring(0, s.length() - 1);
        } else if (s.endsWith("M")) {
            multiplier = 1_000_000;
            s = s.substring(0, s.length() - 1);
        }
        try {
            double v = Double.parseDouble(s.trim());
            if (v <= 0) return 0;
            return (long) (v * multiplier);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private void saveSettings() {
        try {
            String effectiveApiKey = getEffectiveApiKeyFromField();
            PluginSettings settings = new PluginSettings(
                apiUrlField.getText().trim(),
                effectiveApiKey,
                getModelText(),
                host.getUserPromptText(),
                enableSearchCheckBox.isSelected(),
                enableMcpCheckBox.isSelected(),
                BurpMcpUrlField.getText().trim(),
                enableRagMcpCheckBox.isSelected(),
                "",
                ragMcpDocumentsPathField.getText().trim(),
                false,
                "",
                false,
                ""
            );
            // 设置 API 提供者
            settings.setApiProvider((String) apiProviderComboBox.getSelectedItem());
            // 设置上下文预算与自定义参数
            settings.setMaxTokens(maxTokensField.getText().trim());
            settings.setTokenBudgetTokens(parseTokenBudget(tokenBudgetField.getText()));
            settings.setActiveMaxIters(getActiveMaxIters());
            settings.setPassiveMaxIters(getPassiveMaxIters());
            settings.setCustomParameters(customParametersField.getText().trim());
            settings.setThinkingEffort(effortFromLabel((String) thinkingEffortComboBox.getSelectedItem()));
            settings.setApiProfiles(apiProfiles);
            settings.setBurpMcpAuthorization(burpMcpAuthorizationField != null ? burpMcpAuthorizationField.getText().trim() : "");
            // 设置直接查找知识库选项
            settings.setEnableFileSystemAccess(enableFileSystemAccessCheckBox.isSelected());

            // 前置扫描器选项
            settings.setEnablePreScanFilter(enablePreScanCheckbox != null && enablePreScanCheckbox.isSelected());

            // Burp MCP 发包工具开关（false = 屏蔽 http_send_request 系列）
            settings.setEnableBurpMcpSendTools(isBurpMcpSendToolsEnabled());

            // 证据整理 / Loop 模式
            settings.setOrganizerAutoContinue(isOrganizerAutoContinue());
            settings.setOrganizerMaxRounds(getOrganizerMaxRounds());

            // CLI 工具选项
            settings.setEnableCliTool(enableCliToolCheckBox != null && enableCliToolCheckBox.isSelected());
            settings.setEnableFileSystemSandbox(enableFileSystemSandboxCheckBox != null && enableFileSystemSandboxCheckBox.isSelected());
            settings.setCliWhitelist(cliWhitelistArea != null ? cliWhitelistArea.getText() : "");
            settings.setCliToolPrompt(cliToolPromptArea != null ? cliToolPromptArea.getText() : "");

            // 自定义 MCP 配置
            settings.setEnableCustomMcp(enableCustomMcpCheckBox != null && enableCustomMcpCheckBox.isSelected());
            settings.setCustomMcpConfigJson(customMcpConfigArea != null ? customMcpConfigArea.getText() : "");
            // RAG/Chrome MCP 没有独立输入框：保留运行中的值，避免每次保存把旧配置清零
            settings.setRagMcpUrl(apiClient.getRagMcpUrl());
            settings.setEnableChromeMcp(apiClient.isEnableChromeMcp());
            settings.setChromeMcpUrl(apiClient.getChromeMcpUrl());
            apiClient.setCustomMcpConfigJson(settings.isEnableCustomMcp() ? settings.getCustomMcpConfigJson() : "");
            if (passiveScanManager != null && passiveScanManager.getApiClient() != null) {
                passiveScanManager.getApiClient().setCustomMcpConfigJson(settings.isEnableCustomMcp() ? settings.getCustomMcpConfigJson() : "");
            }

            settings.setWorkplaceDirectoryPath(workplaceDirectoryField != null ? workplaceDirectoryField.getText().trim() : "");

            // Plan Mode 配置
            ActiveAnalysisPanel activeAnalysisPanel = host.getActiveAnalysisPanel();
            if (activeAnalysisPanel != null) {
                settings.setEnablePlanMode(activeAnalysisPanel.getPlanModeSelected());
            }
            // Skills 配置
            if (enableSkillsCheckBox != null) {
                settings.setEnableSkills(enableSkillsCheckBox.isSelected());
            }
            if (skillsDirectoryField != null) {
                settings.setSkillsDirectoryPath(skillsDirectoryField.getText().trim());
            }
            if (skillManager != null) {
                settings.setEnabledSkillNames(new java.util.ArrayList<>(skillManager.getEnabledSkillNames()));
            }

            // 联网搜索配置
            if (searchModeComboBox != null) {
                int idx = searchModeComboBox.getSelectedIndex();
                String mode = switch (idx) {
                    case 1 -> "tavily";
                    case 2 -> "google";
                    case 3 -> "duckduckgo";
                    default -> "enableSearch";
                };
                settings.setSearchMode(mode);
            }
            if (tavilyApiKeyField != null) {
                settings.setTavilyApiKey(tavilyApiKeyField.getText().trim());
            }
            if (tavilyBaseUrlField != null) {
                settings.setTavilyBaseUrl(tavilyBaseUrlField.getText().trim());
            }
            if (googleApiKeyField != null) {
                settings.setGoogleSearchApiKey(googleApiKeyField.getText().trim());
            }
            if (googleCsiField != null) {
                settings.setGoogleSearchCsi(googleCsiField.getText().trim());
            }
            apiClient.setSearchMode(settings.getSearchMode());
            apiClient.setTavilyApiKey(settings.getTavilyApiKey());
            apiClient.setTavilyBaseUrl(settings.getTavilyBaseUrl());
            apiClient.setGoogleSearchApiKey(settings.getGoogleSearchApiKey());
            apiClient.setGoogleSearchCsi(settings.getGoogleSearchCsi());
            if (passiveScanManager != null && passiveScanManager.getApiClient() != null) {
                passiveScanManager.getApiClient().setSearchMode(settings.getSearchMode());
                passiveScanManager.getApiClient().setTavilyApiKey(settings.getTavilyApiKey());
                passiveScanManager.getApiClient().setTavilyBaseUrl(settings.getTavilyBaseUrl());
                passiveScanManager.getApiClient().setGoogleSearchApiKey(settings.getGoogleSearchApiKey());
                passiveScanManager.getApiClient().setGoogleSearchCsi(settings.getGoogleSearchCsi());
            }

            // 自定义系统提示词（与默认值相同时存 null，避免冗余序列化）
            if (activeSystemPromptArea != null) {
                String activeText = activeSystemPromptArea.getText();
                settings.setCustomActiveSystemPrompt(
                    activeText.strip().equals(com.ai.analyzer.core.SystemPromptBuilder.getDefaultBasePrompt().strip()) ? null : activeText);
            }
            if (passiveSystemPromptArea != null) {
                String passiveText = passiveSystemPromptArea.getText();
                settings.setCustomPassiveSystemPrompt(
                    passiveText.strip().equals(com.ai.analyzer.scan.pscan.SystemPromptBuilder.getDefaultBasePrompt().strip()) ? null : passiveText);
            }
            // 被动扫描过滤（与默认值相同时存空串）
            if (passiveScanSkipExtensionsArea != null) {
                String extText = passiveScanSkipExtensionsArea.getText();
                settings.setPassiveScanSkipExtensions(
                    extText.strip().equals(PassiveScanTask.getDefaultSkipExtensionsText().strip()) ? "" : extText);
            }
            if (passiveScanDomainBlacklistArea != null) {
                String blacklist = passiveScanDomainBlacklistArea.getText();
                settings.setPassiveScanDomainBlacklist(
                    blacklist.isBlank() ? PassiveScanTask.getDefaultDomainBlacklistText() : blacklist);
            }
            if (passiveScanDomainWhitelistArea != null) {
                settings.setPassiveScanDomainWhitelist(passiveScanDomainWhitelistArea.getText().trim());
            }
            settings.setPassiveScanToolSources(PassiveScanManager.formatToolSources(
                    passiveScanManager != null ? passiveScanManager.getToolSources() : null));

            // 应用系统提示词到 API 客户端
            apiClient.setCustomSystemPrompt(settings.getCustomActiveSystemPrompt());
            apiClient.setEnablePlanMode(settings.isEnablePlanMode());
            if (passiveScanManager != null && passiveScanManager.getApiClient() != null) {
                passiveScanManager.getApiClient().setCustomSystemPrompt(settings.getCustomPassiveSystemPrompt());
                // Skills 配置同步到被动扫描客户端
                passiveScanManager.getApiClient().setEnableSkills(settings.isEnableSkills());
                passiveScanManager.getApiClient().setSkillsDirectoryPath(settings.resolveSkillsDirectoryPath());
            }
            // 应用被动扫描过滤规则
            applyPassiveScanFilters();

            settings.saveTo(new File("ai_analyzer_settings.dat"));
            // 同时写用户主目录，防止 Burp 工作目录变化导致配置漂移（加载时 CWD 优先）
            java.io.File homeSettingsFile = new java.io.File(System.getProperty("user.home"), ".burp_ai_analyzer_settings");
            settings.saveTo(homeSettingsFile);
            setApiKeySecretAndMask(effectiveApiKey);

            // 保存即生效：核心 API 配置推送到运行中的客户端（触发 runtime 重建，
            // 解决“在 AI 停止输出后切换 LLM API 不生效”）
            apiClient.setApiProvider((String) apiProviderComboBox.getSelectedItem());
            apiClient.setApiUrl(apiUrlField.getText().trim());
            apiClient.setApiKey(effectiveApiKey);
            apiClient.setModel(getModelText());
            apiClient.setMaxTokens(maxTokensField.getText().trim());
            apiClient.setActiveMaxIters(getActiveMaxIters());
            apiClient.setCustomParameters(customParametersField.getText().trim());
            apiClient.setThinkingEffort(settings.getThinkingEffort());
            if (passiveScanManager != null && passiveScanManager.getApiClient() != null) {
                PassiveScanApiClient psClient = passiveScanManager.getApiClient();
                psClient.setApiProvider((String) apiProviderComboBox.getSelectedItem());
                psClient.setApiUrl(apiUrlField.getText().trim());
                psClient.setApiKey(effectiveApiKey);
                psClient.setModel(getModelText());
                psClient.setMaxTokens(maxTokensField.getText().trim());
                psClient.setCustomParameters(customParametersField.getText().trim());
                psClient.setThinkingEffort(settings.getThinkingEffort());
            }
            syncApiConfigToSidebar();

            api.logging().logToOutput("设置已保存");
            host.flashStatusMessage("设置已保存 ✔");
            scheduleWarmup();
        } catch (Exception e) {
            host.flashStatusMessage("保存设置失败: " + e.getMessage());
            api.logging().logToError("保存设置失败: " + e.getMessage());
        }
    }

    private void flashStatusMessage(String message) {
        host.flashStatusMessage(message);
    }

    /**
     * 自动加载配置文件（在插件初始化时调用）
     * 优先从当前目录加载，如果不存在则从用户主目录加载
     */
    public void autoLoadSettings() {
        PluginSettings settings = null;

        // 优先尝试从当前目录加载
        java.io.File localSettingsFile = new java.io.File("ai_analyzer_settings.dat");
        if (localSettingsFile.exists()) {
            try {
                settings = PluginSettings.loadCompat(localSettingsFile);
                if (settings != null) {
                    applySettings(settings);
                    api.logging().logToOutput("已自动加载配置文件: ai_analyzer_settings.dat");
                    return;
                }
            } catch (Exception e) {
                // 如果加载失败，继续尝试用户主目录
            }
        }

        // 如果当前目录没有配置文件，尝试从用户主目录加载
        java.io.File userSettingsFile = new java.io.File(System.getProperty("user.home"), ".burp_ai_analyzer_settings");
        if (userSettingsFile.exists()) {
            try {
                settings = PluginSettings.loadCompat(userSettingsFile);
                if (settings != null) {
                    applySettings(settings);
                    api.logging().logToOutput("已自动加载配置文件: " + userSettingsFile.getAbsolutePath());
                    return;
                }
            } catch (Exception e) {
                // 加载失败，使用默认值
            }
        }

        // 如果没有找到配置文件，使用默认值（不输出日志，这是正常情况）
        scheduleWarmup();
    }

    private final java.util.concurrent.atomic.AtomicBoolean warmupPending =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * 插件加载/设置保存后延迟预热 AgentScope 运行时（守护线程）。
     * 只建本地对象与 MCP 连接，不发送真实 LLM 请求，避免产生 token 费用。
     */
    private void scheduleWarmup() {
        if (!warmupPending.compareAndSet(false, true)) {
            return;
        }
        Thread t = new Thread(() -> {
            try {
                // 等 Burp/UI 初始化稳定，避免和启动阶段争抢网络与磁盘
                Thread.sleep(2500);
                if (apiClient != null) {
                    apiClient.warmup();
                }
                if (sidebarApiClient != null) {
                    sidebarApiClient.warmup();
                }
                if (organizerApiClient != null) {
                    organizerApiClient.warmup();
                }
                if (passiveScanManager != null) {
                    passiveScanManager.getApiClient().warmup();
                }
                // 多会话并行：预热所有打开会话的运行时（不发送 LLM 请求）
                for (AgentApiClient client : extraAgentClients()) {
                    try {
                        if (client != null) client.warmup();
                    } catch (Exception ignored) {
                    }
                }
                api.logging().logToOutput("[Warmup] AgentScope 运行时预热完成");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                api.logging().logToOutput("[Warmup] 预热失败（不影响正常使用）: " + e.getMessage());
            } finally {
                warmupPending.set(false);
            }
        }, "agent-warmup");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 应用设置到UI和API客户端
     */
    private void applySettings(PluginSettings settings) {
        // API 提供者（需要在其他设置之前应用，因为会影响 UI 状态）
        String provider = settings.getApiProvider();
        apiProviderComboBox.setSelectedItem(provider);
        // 根据提供者设置功能开关的启用状态
        boolean isDashScope = "DashScope".equals(provider);
        boolean isAnthropic = "Anthropic兼容".equals(provider);
        apiUrlField.setText(settings.getApiUrl());
        setApiKeySecretAndMask(settings.getApiKey());
        setModelText(settings.getModel());
        maxTokensField.setText(settings.getMaxTokens());
        if (tokenBudgetField != null) {
            tokenBudgetField.setText(settings.getTokenBudgetTokens() > 0
                    ? String.valueOf(settings.getTokenBudgetTokens()) : "");
        }
        com.ai.analyzer.util.TokenUsageTracker.instance().setBudget(settings.getTokenBudgetTokens());
        if (activeMaxItersField != null) {
            activeMaxItersField.setText(String.valueOf(settings.getActiveMaxIters()));
        }
        if (passiveMaxItersField != null) {
            passiveMaxItersField.setText(String.valueOf(settings.getPassiveMaxIters()));
        }
        customParametersField.setText(settings.getCustomParameters());
        if (thinkingEffortComboBox != null) {
            thinkingEffortComboBox.setSelectedItem(labelFromEffort(settings.getThinkingEffort()));
        }
        apiClient.setThinkingEffort(settings.getThinkingEffort());
        apiProfiles.clear();
        apiProfiles.addAll(settings.getApiProfiles());
        refreshApiProfileCombo();
        if (workplaceDirectoryField != null) {
            workplaceDirectoryField.setText(settings.getWorkplaceDirectoryPath());
        }
        ActiveAnalysisPanel activeAnalysisPanel = host.getActiveAnalysisPanel();
        if (activeAnalysisPanel != null) {
            activeAnalysisPanel.setPlanModeSelected(settings.isEnablePlanMode());
        }
        host.forEachActivePanel(p -> p.setPlanModeSelected(settings.isEnablePlanMode()));
        apiClient.setEnablePlanMode(settings.isEnablePlanMode());
        host.setPromptTextForAllModes(settings.getUserPrompt());
        enableSearchCheckBox.setSelected(settings.isEnableSearch());

        // 联网搜索配置
        String searchMode = settings.getSearchMode();
        if (searchModeComboBox != null) {
            int searchIdx = switch (searchMode) {
                case "tavily" -> 1;
                case "google" -> 2;
                case "duckduckgo" -> 3;
                default -> 0;
            };
            searchModeComboBox.setSelectedIndex(searchIdx);
            boolean isTavily = "tavily".equals(searchMode);
            boolean isGoogle = "google".equals(searchMode);
            boolean isToolSearch = isTavily || isGoogle || "duckduckgo".equals(searchMode);
            if (tavilyApiKeyField != null) tavilyApiKeyField.setEnabled(isTavily);
            if (tavilyBaseUrlField != null) tavilyBaseUrlField.setEnabled(isTavily);
            if (googleApiKeyField != null) googleApiKeyField.setEnabled(isGoogle);
            if (googleCsiField != null) googleCsiField.setEnabled(isGoogle);
        }
        if (tavilyApiKeyField != null) {
            tavilyApiKeyField.setText(settings.getTavilyApiKey());
        }
        if (tavilyBaseUrlField != null) {
            tavilyBaseUrlField.setText(settings.getTavilyBaseUrl());
        }
        if (googleApiKeyField != null) {
            googleApiKeyField.setText(settings.getGoogleSearchApiKey());
        }
        if (googleCsiField != null) {
            googleCsiField.setText(settings.getGoogleSearchCsi());
        }

        // CLI 工具配置（第三个标签页）
        if (enableCliToolCheckBox != null) {
            enableCliToolCheckBox.setSelected(settings.isEnableCliTool());
        }
        if (enableFileSystemSandboxCheckBox != null) {
            enableFileSystemSandboxCheckBox.setSelected(settings.isEnableFileSystemSandbox());
        }
        updateSandboxStateLabel(settings.isEnableFileSystemSandbox());
        if (cliWhitelistArea != null) {
            cliWhitelistArea.setText(settings.getCliWhitelist());
            cliWhitelistArea.setEnabled(settings.isEnableCliTool());
        }
        if (cliToolPromptArea != null) {
            cliToolPromptArea.setText(settings.getCliToolPrompt());
            cliToolPromptArea.setEnabled(settings.isEnableCliTool());
        }

        // Burp MCP 配置
        enableMcpCheckBox.setSelected(settings.isEnableMcp());
        BurpMcpUrlField.setText(settings.getMcpUrl());
        BurpMcpUrlField.setEnabled(settings.isEnableMcp());
        if (burpMcpAuthorizationField != null) {
            burpMcpAuthorizationField.setText(settings.getBurpMcpAuthorization());
            burpMcpAuthorizationField.setEnabled(settings.isEnableMcp());
        }
        if (enableBurpMcpSendToolsCheckBox != null) {
            enableBurpMcpSendToolsCheckBox.setSelected(settings.isEnableBurpMcpSendTools());
            apiClient.setEnableBurpMcpSendTools(settings.isEnableBurpMcpSendTools());
        }

        // RAG MCP 配置
        enableRagMcpCheckBox.setSelected(settings.isEnableRagMcp());
        ragMcpDocumentsPathField.setText(settings.getRagMcpDocumentsPath());
        ragMcpDocumentsPathField.setEnabled(settings.isEnableRagMcp());

        // 自定义 MCP 配置
        boolean hasSavedCustomMcp = false;
        if (customMcpConfigArea != null) {
            String customMcp = settings.getCustomMcpConfigJson();
            hasSavedCustomMcp = customMcp != null && !customMcp.trim().isEmpty();
            if (!hasSavedCustomMcp) {
                customMcpConfigArea.setText(com.ai.analyzer.agent.mcpclient.CustomMcpConfigParser.defaultConfigJson());
            } else {
                customMcpConfigArea.setText(customMcp);
            }
        }
        if (enableCustomMcpCheckBox != null) {
            // 启用状态只认显式保存的 enableCustomMcp 标志；
            // 仅“保存了 JSON 配置但未启用”时保持关闭，避免用户关掉后重启回弹
            enableCustomMcpCheckBox.setSelected(settings.isEnableCustomMcp());
            if (customMcpConfigArea != null) {
                customMcpConfigArea.setEnabled(enableCustomMcpCheckBox.isSelected());
            }
            validateCustomMcpConfig();
        }

        // 直接查找知识库配置
        enableFileSystemAccessCheckBox.setSelected(settings.isEnableFileSystemAccess());
        // 如果 RAG MCP 或直接查找知识库任一启用，则启用文档路径输入框
        ragMcpDocumentsPathField.setEnabled(settings.isEnableRagMcp() || settings.isEnableFileSystemAccess());

        // 更新API客户端配置
        apiClient.setApiProvider(settings.getApiProvider());
        apiClient.setApiUrl(settings.getApiUrl());
        apiClient.setApiKey(settings.getApiKey());
        apiClient.setModel(settings.getModel());
        apiClient.setMaxTokens(settings.getMaxTokens());
        apiClient.setActiveMaxIters(settings.getActiveMaxIters());
        apiClient.setCustomParameters(settings.getCustomParameters());
        apiClient.setEnableSearch(settings.isEnableSearch());
        apiClient.setSearchMode(settings.getSearchMode());
        apiClient.setTavilyApiKey(settings.getTavilyApiKey());
        apiClient.setTavilyBaseUrl(settings.getTavilyBaseUrl());
        apiClient.setGoogleSearchApiKey(settings.getGoogleSearchApiKey());
        apiClient.setGoogleSearchCsi(settings.getGoogleSearchCsi());
        apiClient.setEnableMcp(settings.isEnableMcp());
        apiClient.setBurpMcpUrl(settings.getMcpUrl());
        apiClient.setBurpMcpAuthorization(settings.getBurpMcpAuthorization());
        apiClient.setEnableRagMcp(settings.isEnableRagMcp());
        apiClient.setRagMcpUrl(settings.getRagMcpUrl());
        apiClient.setEnableChromeMcp(settings.isEnableChromeMcp());
        apiClient.setChromeMcpUrl(settings.getChromeMcpUrl());
        apiClient.setRagMcpDocumentsPath(settings.getRagMcpDocumentsPath());
        apiClient.setCustomMcpConfigJson(settings.isEnableCustomMcp() ? settings.getCustomMcpConfigJson() : "");
        apiClient.setEnableFileSystemAccess(settings.isEnableFileSystemAccess());

        apiClient.setWorkplaceDirectoryPath(settings.getWorkplaceDirectoryPath());
        applyWorkplaceToDerivedPaths(true, true);

        // 被动扫描单轮上限（独立于主动端）
        if (passiveScanManager != null && passiveScanManager.getApiClient() != null) {
            passiveScanManager.getApiClient().setPassiveMaxIters(settings.getPassiveMaxIters());
        }

        // 前置扫描器配置
        if (enablePreScanCheckbox != null) {
            enablePreScanCheckbox.setSelected(settings.isEnablePreScanFilter());
            if (preScanFilterManager != null) {
                if (settings.isEnablePreScanFilter()) {
                    preScanFilterManager.enable();
                } else {
                    preScanFilterManager.disable();
                }
            }
        }

        if (organizerAutoContinueCheckBox != null) {
            organizerAutoContinueCheckBox.setSelected(settings.isOrganizerAutoContinue());
            // 同步主动面板的「Loop 模式」框（applySettings 不触发 ActionEvent，要手动推）
            if (host != null) {
                final boolean loopEnabled = settings.isOrganizerAutoContinue();
                host.forEachActivePanel(p -> p.syncLoopCheckbox(loopEnabled));
            }
        }
        if (organizerRoundsSpinner != null) {
            organizerRoundsSpinner.setValue(settings.getOrganizerMaxRounds());
        }

        // Skills 配置
        if (enableSkillsCheckBox != null) {
            enableSkillsCheckBox.setSelected(settings.isEnableSkills());
            apiClient.setEnableSkills(settings.isEnableSkills());
        }
        if (skillsDirectoryField != null) {
            settings.getSkillsDirectoryPath(); // 触发 resolveUnderWorkplace
            // 如果 workplace 设置了，skills 目录会自动推导
            if (settings.hasWorkplaceDirectory()) {
                skillsDirectoryField.setText(settings.resolveSkillsDirectoryPath());
            } else if (!settings.getSkillsDirectoryPath().isEmpty()) {
                skillsDirectoryField.setText(settings.getSkillsDirectoryPath());
            }
        }
        if (skillManager != null) {
            skillManager.setSkillsDirectoryPath(settings.resolveSkillsDirectoryPath());
            skillManager.setEnabledSkillNames(new java.util.HashSet<>(settings.getEnabledSkillNames()));
        }
        apiClient.setSkillsDirectoryPath(settings.resolveSkillsDirectoryPath());

        // CLI 工具配置
        if (enableCliToolCheckBox != null) {
            enableCliToolCheckBox.setSelected(settings.isEnableCliTool());
            apiClient.setEnableCliTool(settings.isEnableCliTool());
        }
        if (enableFileSystemSandboxCheckBox != null) {
            enableFileSystemSandboxCheckBox.setSelected(settings.isEnableFileSystemSandbox());
            apiClient.setEnableFileSystemSandbox(settings.isEnableFileSystemSandbox());
        }
        updateSandboxStateLabel(settings.isEnableFileSystemSandbox());
        if (cliWhitelistArea != null) {
            cliWhitelistArea.setText(settings.getCliWhitelist());
            cliWhitelistArea.setEnabled(settings.isEnableCliTool());
            apiClient.setCliWhitelist(settings.getCliWhitelist());
        }
        if (cliToolPromptArea != null) {
            cliToolPromptArea.setText(settings.getCliToolPrompt());
            cliToolPromptArea.setEnabled(settings.isEnableCliTool());
            apiClient.setCliToolPrompt(settings.getCliToolPrompt());
        }

        // 自定义系统提示词
        if (activeSystemPromptArea != null) activeSystemPromptArea.setText(settings.getCustomActiveSystemPrompt());
        if (passiveSystemPromptArea != null) passiveSystemPromptArea.setText(settings.getCustomPassiveSystemPrompt());
        apiClient.setCustomSystemPrompt(settings.getCustomActiveSystemPrompt());
        if (passiveScanManager != null && passiveScanManager.getApiClient() != null) {
            passiveScanManager.getApiClient().setCustomSystemPrompt(settings.getCustomPassiveSystemPrompt());
            // Skills 配置同步到被动扫描客户端
            passiveScanManager.getApiClient().setEnableSkills(settings.isEnableSkills());
            passiveScanManager.getApiClient().setSkillsDirectoryPath(settings.resolveSkillsDirectoryPath());
        }

        // 被动扫描过滤配置
        if (passiveScanSkipExtensionsArea != null) {
            String savedExt = settings.getPassiveScanSkipExtensions();
            // 空串表示「使用默认」；必须把默认值回显出来，否则重启后输入框是空的，
            // 用户会误以为扩展名过滤没生效。
            passiveScanSkipExtensionsArea.setText(
                savedExt.isBlank() ? PassiveScanTask.getDefaultSkipExtensionsText() : savedExt);
        }
        if (passiveScanDomainBlacklistArea != null) {
            String savedBlacklist = settings.getPassiveScanDomainBlacklist();
            passiveScanDomainBlacklistArea.setText(
                savedBlacklist.isBlank()
                    ? PassiveScanTask.getDefaultDomainBlacklistText()
                    : savedBlacklist);
        }
        if (passiveScanDomainWhitelistArea != null) {
            passiveScanDomainWhitelistArea.setText(settings.getPassiveScanDomainWhitelist());
        }
        if (passiveScanManager != null) {
            passiveScanManager.setToolSources(PassiveScanManager.parseToolSources(
                    settings.getPassiveScanToolSources()));
        }
        // 流量来源勾选在「请求分析」页的被动扫描设置条里，通知它刷新显示
        if (host != null) {
            host.refreshPassiveScanSources();
        }
        applyPassiveScanFilters();
        syncApiConfigToSidebar();
        refreshCachePanel();
    }

    private void setPromptTextForAllModes(String text) {
        host.setPromptTextForAllModes(text);
    }

    private boolean settingsEnableCustomMcp() {
        return enableCustomMcpCheckBox != null && enableCustomMcpCheckBox.isSelected();
    }

    /**
     * 手动加载设置（用户点击"加载设置"按钮时调用）
     */
    private void loadSettings() {
        java.io.File local = new java.io.File("ai_analyzer_settings.dat");
        java.io.File home = new java.io.File(System.getProperty("user.home"), ".burp_ai_analyzer_settings");
        java.io.File source = local.exists() ? local : (home.exists() ? home : null);
        if (source == null) {
            flashStatusMessage("未找到配置文件");
            api.logging().logToError("加载设置失败: 当前目录与用户主目录均无配置文件");
            return;
        }
        try {
            PluginSettings settings = PluginSettings.loadCompat(source);
            applySettings(settings);

            api.logging().logToOutput("设置已加载: " + source.getAbsolutePath());
            flashStatusMessage("设置已加载 ✔");
            scheduleWarmup();
        } catch (Exception e) {
            api.logging().logToError("加载设置失败: " + e.getMessage());
            flashStatusMessage("加载设置失败: " + e.getMessage());
        }
    }

    public void updateApiClientConfigForAnalysis() {
        apiClient.setApiProvider((String) apiProviderComboBox.getSelectedItem());
        apiClient.setApiUrl(apiUrlField.getText().trim());
        apiClient.setApiKey(getEffectiveApiKeyFromField());
        apiClient.setModel(getModelText());
        apiClient.setCustomParameters(customParametersField.getText().trim());
        apiClient.setMaxTokens(maxTokensField.getText().trim());
        apiClient.setThinkingEffort(effortFromLabel(
                thinkingEffortComboBox == null ? null : (String) thinkingEffortComboBox.getSelectedItem()));
        com.ai.analyzer.util.TokenUsageTracker.instance().setBudget(parseTokenBudget(tokenBudgetField.getText()));
        apiClient.setEnableSearch(enableSearchCheckBox.isSelected());
        syncApiConfigToSidebar();
    }

    /** 当前 UI 选择的思考强度（"" / low / medium / high）。 */
    public String getThinkingEffort() {
        return effortFromLabel(
                thinkingEffortComboBox == null ? null : (String) thinkingEffortComboBox.getSelectedItem());
    }

    public void setPassiveScanManager(PassiveScanManager mgr) {
        this.passiveScanManager = mgr;
    }

    public void setSidebarApiClient(AgentApiClient client) {
        this.sidebarApiClient = client;
    }

    public void setOrganizerApiClient(AgentApiClient client) {
        this.organizerApiClient = client;
    }

    /** 供请求分析页在开始扫描前把当前配置同步给侧栏 agent。 */
    public void syncApiConfigToAgents() {
        syncApiConfigToSidebar();
    }

    public void setActiveAnalysisPanel(ActiveAnalysisPanel panel) {
        this.activeAnalysisPanel = panel;
    }
}
