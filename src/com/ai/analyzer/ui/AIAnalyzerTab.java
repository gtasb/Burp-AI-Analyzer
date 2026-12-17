package com.ai.analyzer.ui;

import burp.api.montoya.MontoyaApi;
import burp.api.montoya.core.ToolType;
import burp.api.montoya.http.message.HttpRequestResponse;

import com.ai.analyzer.core.AgentApiClient;
import com.ai.analyzer.project.ProjectContext;
import com.ai.analyzer.project.ProjectManager;
import com.ai.analyzer.core.RequestData;
import com.ai.analyzer.scan.pscan.PassiveScanApiClient;
import com.ai.analyzer.scan.pscan.PassiveScanManager;
import com.ai.analyzer.scan.pscan.ScanResult;
import com.ai.analyzer.util.AppLogBuffer;
import com.ai.analyzer.util.DebugContext;
import com.ai.analyzer.util.MarkdownRenderer;
import com.ai.analyzer.scan.rulesmatch.PreScanFilterManager;
import com.ai.analyzer.ui.active.ActiveAnalysisPanel;
import com.ai.analyzer.ui.active.ActiveSessionWorkspace;
import com.ai.analyzer.ui.active.PassiveDataSource;

import javax.swing.*;
import javax.swing.event.ListSelectionEvent;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.table.DefaultTableModel;
import javax.swing.text.StyledDocument;
import javax.swing.text.JTextComponent;
import java.awt.*;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import burp.api.montoya.http.message.requests.HttpRequest;
import burp.api.montoya.http.message.responses.HttpResponse;
import burp.api.montoya.ui.editor.HttpRequestEditor;
import burp.api.montoya.ui.editor.HttpResponseEditor;

public class AIAnalyzerTab extends JPanel {
    private final MontoyaApi api;
    private final AgentApiClient apiClient;
    /** 侧栏聊天的独立 agent（与主动分析拆分） */
    private final AgentApiClient sidebarApiClient;
    /** 证据整理与攻击向量指引 agent（独立上下文；作为配置载体，实际会话由多会话工作区各自创建） */
    private final AgentApiClient organizerClient;
    private final PreScanFilterManager preScanFilterManager;
    /** 项目：会话、资产图谱、agent 状态的隔离边界 */
    private final ProjectManager projectManager;
    private ProjectBar projectBar;
    private ProjectManagePanel projectManagePanel;
    private GraphViewerPanel graphViewerPanel;
    /** 切换进行中：拒绝重复切换 */
    private final java.util.concurrent.atomic.AtomicBoolean switchingProject = new java.util.concurrent.atomic.AtomicBoolean();
    private SettingsPanel settingsPanel;

    private HttpRequestEditor requestEditor;
    private HttpResponseEditor responseEditor;
    private JTextArea userPromptArea;
    private JTextPane resultTextPane;
    private JButton analyzeButton;
    private JButton clearButton;
    private JButton deleteRequestButton;
    private JButton clearAllRequestsButton;
    private JButton skipScanButton;
    private JButton stopButton;
    private JComboBox<String> analysisModeComboBox;
    private CardLayout centerModeCardLayout;
    private JPanel centerModeCardPanel;
    private JPanel passiveControlDetailsPanel;
    private JTextArea passiveModePromptArea;
    private boolean activeModeSelected = false;
    private ActiveAnalysisPanel activeAnalysisPanel;
    /** 多会话工作区（左侧会话栏 + 每个会话一个主动面板，可并行运行） */
    private com.ai.analyzer.ui.active.ActiveSessionWorkspace activeSessionWorkspace;

    private final PassiveDataSource passiveDataSource = new PassiveDataSource() {
        @Override
        public int getSelectedViewRow() {
            return (passiveScanTable == null) ? -1 : passiveScanTable.getSelectedRow();
        }

        @Override
        public Object selectionForViewRow(int viewRow) {
            if (passiveScanTable == null || viewRow < 0) return null;
            int modelRow = passiveScanTable.convertRowIndexToModel(viewRow);
            Integer id = (Integer) passiveScanTableModel.getValueAt(modelRow, 0);
            if (id != null && passiveScanManager != null) {
                ScanResult sr = passiveScanManager.getResultById(id);
                if (sr != null) return sr;
            }
            if (modelRow < requestList.size()) {
                return requestList.get(modelRow);
            }
            return null;
        }

        @Override
        public List<Object> getSelectedSelections() {
            List<Object> out = new ArrayList<>();
            if (passiveScanTable == null) return out;
            for (int viewRow : passiveScanTable.getSelectedRows()) {
                Object sel = selectionForViewRow(viewRow);
                if (sel != null) out.add(sel);
            }
            return out;
        }

        @Override
        public HttpRequestResponse selectedRequestResponse() {
            Object sel = selectionForViewRow(getSelectedViewRow());
            if (sel instanceof ScanResult sr && sr.getRequestResponse() != null) {
                return sr.getRequestResponse();
            }
            if (sel instanceof RequestData rd && rd.getRequest() != null && !rd.getRequest().isEmpty()) {
                try {
                    HttpRequest httpRequest = HttpRequest.httpRequest(rd.getRequest());
                    return HttpRequestResponse.httpRequestResponse(httpRequest, HttpResponse.httpResponse());
                } catch (Exception ignored) {
                }
            }
            return null;
        }
    };

    private List<RequestData> requestList;
    private int nextRequestId = 1;

    private PassiveScanManager passiveScanManager;
    private JCheckBox enablePassiveScanCheckBox;
    private JSpinner threadCountSpinner;
    /** 程序化同步「启用被动扫描」勾选时抑制 action 回调 */
    private boolean updatingPassiveScanToggle;
    /** 被动扫描流量来源勾选（位于「设置」框内） */
    private JCheckBox psSourceProxy;
    private JCheckBox psSourceRepeater;
    private JCheckBox psSourceScanner;
    private JCheckBox psSourceIntruder;
    private JCheckBox psSourceExtensions;
    private boolean updatingPassiveSourceChecks;
    private com.ai.analyzer.scan.active.ActiveAuditManager activeAuditManager;
    private JButton auditQueueButton;
    private JLabel passiveScanStatusLabel;
    private JLabel tokenUsageLabel;
    private JProgressBar passiveScanProgressBar;
    private JTable passiveScanTable;
    private DefaultTableModel passiveScanTableModel;
    private JTextPane passiveScanResultPane;
    /** 被动扫描结果面板的滚动条（与 passiveScanResultPane 配套，不随模式切换而改指） */
    private JScrollPane passiveScanScrollPane;
    /**
     * 每个结果 id 一份流式缓冲。
     *
     * <p>原先只有一个共享 StringBuilder + 一个 currentStreamingId：切换行会清空并把
     * 不同请求的输出混在一起；并发扫描时后一个请求还会顶掉前一个的「当前流式结果」，
     * 导致输出被丢弃。改为按 id 隔离后，切换行渲染对应缓冲，互不干扰。
     */
    private final java.util.Map<Integer, StringBuilder> pscanStreamBuffers = new java.util.concurrent.ConcurrentHashMap<>();
    /** 增量渲染进度（已写入 JTextPane 的字符数），按结果 id 记录 */
    private final java.util.Map<Integer, Integer> pscanRenderedLen = new java.util.concurrent.ConcurrentHashMap<>();
    /** 当前已完整渲染（Markdown 快照）过的结果 id */
    private final java.util.Set<Integer> pscanSnapshotDone = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 流式缓冲上限，防止长时间被动扫描累积过多中间文本 */
    private static final int MAX_STREAM_BUFFER_CHARS = 512 * 1024;
    /** 流式渲染节流：纯文本追加间隔 */
    private static final long PSCAN_PLAIN_MS = 150;
    /** 流式渲染节流：完整 Markdown 快照间隔 */
    private static final long PSCAN_MD_MS = 2000;
    private final long[] pscanPlainTime = {0L};
    private final long[] pscanMdTime = {0L};
    /** 主动分析运行时，被动流式渲染暂停（两者在被动模式下共用同一个结果面板） */
    private volatile boolean activeAnalysisRunning;
    private static final String MODE_PASSIVE = "被动模式";
    private static final String MODE_ACTIVE = "主动模式";
    private static final String CARD_PASSIVE = "passive";
    private static final String CARD_ACTIVE = "active";

    public AIAnalyzerTab(MontoyaApi api, PreScanFilterManager preScanFilterManager) {
        this.api = api;
        this.preScanFilterManager = preScanFilterManager;
        this.apiClient = new AgentApiClient(
            api,
            "https://dashscope.aliyuncs.com/api/v1",
            ""
        );
        // 侧栏 agent 独立实例：与主动分析不再共用运行时/session/单航班锁
        this.sidebarApiClient = new AgentApiClient(
            api,
            "https://dashscope.aliyuncs.com/api/v1",
            "",
            com.ai.analyzer.core.AgentRole.SIDEBAR
        );
        this.organizerClient = new AgentApiClient(
            api,
            "https://dashscope.aliyuncs.com/api/v1",
            "",
            com.ai.analyzer.core.AgentRole.ORGANIZER
        );
        this.requestEditor = api.userInterface().createHttpRequestEditor();
        this.responseEditor = api.userInterface().createHttpResponseEditor();
        this.requestList = new ArrayList<>();

        // 项目管理器先用回落目录打开；设置加载后经 onWorkplaceRootChanged 切到配置的工作区根
        this.projectManager = new ProjectManager(null,
                msg -> api.logging().logToError("[Project] " + msg));
        // 先不绑定：设置加载后才知道真正的工作区根，提前绑定会在回落目录里写状态文件
        projectManager.addListener(change -> {
            if (change == ProjectManager.Change.SWITCHED) {
                // 工作区根变化或切换完成：在调用线程重绑（会取消各 agent 的在途流），界面回 EDT 刷新
                bindClientsToCurrentProject();
                SwingUtilities.invokeLater(this::onProjectSwitched);
            }
        });

        // 先创建 settingsPanel，createMainPanel 里的 syncApiConfigToPassiveScan 会用到它
        settingsPanel = new SettingsPanel(api, apiClient, preScanFilterManager,
            null, null, createSettingsHost());

        initializeUI();
        passiveScanManager.setProjectSupplier(projectManager::current);
        settingsPanel.autoLoadSettings();
        // 设置没有改变工作区根（未配置或与回落目录相同）时不会触发 SWITCHED，这里补绑一次
        if (apiClient.project() != projectManager.current()) {
            bindClientsToCurrentProject();
            SwingUtilities.invokeLater(this::onProjectSwitched);
        }
        uiReady = true;
        // 项目元数据变化（改范围/说明）后被动运行时的提示词要重建；删除的项目释放其运行时
        projectManager.addListener(change -> {
            if (change == ProjectManager.Change.PROJECTS && passiveScanManager != null
                    && passiveScanManager.getApiClient() != null) {
                passiveScanManager.getApiClient().releaseClosedProjects();
                passiveScanManager.getApiClient().releaseProject(projectManager.current());
            }
        });
        if (activeAnalysisPanel != null) {
            activeAnalysisPanel.reloadRunHistory();
        }
    }

    private void initializeUI() {
        setLayout(new BorderLayout(10, 10));
        setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        JTabbedPane mainTabbedPane = new JTabbedPane();

        JPanel mainPanel = createMainPanel();
        mainTabbedPane.addTab("请求分析", mainPanel);

        // createMainPanel 创建了 passiveScanManager 和 activeAnalysisPanel，现在回填给 settingsPanel
        settingsPanel.setPassiveScanManager(passiveScanManager);
        settingsPanel.setSidebarApiClient(sidebarApiClient);
        settingsPanel.setOrganizerApiClient(organizerClient);
        settingsPanel.setActiveAnalysisPanel(activeAnalysisPanel);
        settingsPanel.addTabsTo(mainTabbedPane);

        projectManagePanel = new ProjectManagePanel(projectManager, this::switchProject);
        mainTabbedPane.insertTab("项目", null, projectManagePanel, "项目管理：会话与资产图谱按项目隔离", 1);

        // 资产图谱可视化：按 Origin 查看当前项目的 SQLite 资产图谱
        graphViewerPanel = new GraphViewerPanel(projectManager);
        mainTabbedPane.addTab("资产图谱", graphViewerPanel);

        JPanel mcpTrafficPanel = createMcpTrafficTabPanel();
        mainTabbedPane.addTab("Logger", mcpTrafficPanel);

        JPanel debugPanel = createDebugLogTabPanel();
        mainTabbedPane.addTab("Debug", debugPanel);

        projectBar = new ProjectBar(projectManager, this::switchProject);
        add(projectBar, BorderLayout.NORTH);
        add(mainTabbedPane, BorderLayout.CENTER);
    }

    // ================= 项目切换 =================

    public ProjectManager getProjectManager() {
        return projectManager;
    }

    private void bindClientsToCurrentProject() {
        ProjectContext ctx = projectManager.current();
        apiClient.bindProject(ctx);
        sidebarApiClient.bindProject(ctx);
        organizerClient.bindProject(ctx);
    }

    /**
     * 所有项目变更（切换项目、更换工作区根）在这一个线程上串行执行：
     * 两者并发时，各自的 SWITCHED 监听会以不确定的顺序重绑客户端，可能把 agent 绑到已关闭的旧项目上。
     */
    private final java.util.concurrent.ExecutorService projectOps =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "AI-Project-Ops");
                t.setDaemon(true);
                return t;
            });
    /** 构造完成前（设置加载期间）的根变更同步执行，后续补绑逻辑依赖它已生效 */
    private volatile boolean uiReady;

    /** 切换项目：先停前台 agent 并限时等待收尾，再切换。被动扫描不停（在途任务已绑定所属项目）。 */
    public void switchProject(String projectId) {
        if (projectId == null) return;
        runProjectOp(() -> {
            if (!projectId.equals(projectManager.current().id())) {
                projectManager.switchTo(projectId);
            }
        });
    }

    private void changeWorkplaceRoot(java.nio.file.Path root) {
        if (!uiReady) {
            projectManager.setRoot(root);
            return;
        }
        runProjectOp(() -> projectManager.setRoot(root));
    }

    private void runProjectOp(Runnable op) {
        if (!switchingProject.compareAndSet(false, true)) {
            // 已有变更在排队：串行执行器保证顺序，这里只需排进去
        }
        onEdt(() -> {
            if (projectBar != null) projectBar.setSwitching(true);
            stopAnalysis();
            sidebarApiClient.cancelStreaming();
        });
        projectOps.submit(() -> {
            try {
                awaitForegroundIdle(8_000);
                // 仍未收尾的流已被取消，它们绑定的是旧项目，迟到的结果只会落回旧项目
                op.run();
            } catch (Exception e) {
                SwingUtilities.invokeLater(() -> ProjectManagePanel.showError(this, "切换项目失败: " + e.getMessage()));
            } finally {
                switchingProject.set(false);
                SwingUtilities.invokeLater(() -> {
                    if (projectBar != null) projectBar.setSwitching(false);
                });
            }
        });
    }

    private void awaitForegroundIdle(long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        if (activeSessionWorkspace != null) {
            activeSessionWorkspace.awaitIdle(Math.max(0, deadline - System.currentTimeMillis()));
        }
        while (System.currentTimeMillis() < deadline
                && sidebarApiClient.isAnalysisInFlight()) {
            Thread.sleep(100);
        }
    }

    private static void onEdt(Runnable r) {
        if (SwingUtilities.isEventDispatchThread()) r.run();
        else {
            try {
                SwingUtilities.invokeAndWait(r);
            } catch (Exception ignored) {
            }
        }
    }

    /** 切换完成后的界面刷新（EDT）。 */
    private void onProjectSwitched() {
        if (activeSessionWorkspace != null) {
            // 多会话工作区按新项目重建：关闭所有旧会话运行时，恢复该项目上次的会话
            activeSessionWorkspace.reloadForCurrentProject(projectManager.current());
        }
        rebuildPassiveScanTable();
        if (settingsPanel != null) settingsPanel.refreshCachePanel();
        api.logging().logToOutput("[Project] 当前项目: " + projectManager.current().project().name());
    }

    /** 被动结果表只显示当前项目的结果。 */
    private void rebuildPassiveScanTable() {
        if (passiveScanTableModel == null || passiveScanManager == null) return;
        passiveScanTable.clearSelection();
        passiveScanTableModel.setRowCount(0);
        clearHttpEditors();
        if (passiveScanResultPane != null) passiveScanResultPane.setText("");
        for (ScanResult r : passiveScanManager.getScanResults(projectManager.current())) {
            updatePassiveScanTable(r);
        }
    }

    private SettingsPanel.SettingsHost createSettingsHost() {
        return new SettingsPanel.SettingsHost() {
            @Override
            public ActiveAnalysisPanel getActiveAnalysisPanel() {
                return activeAnalysisPanel;
            }

            @Override
            public void onSettingsApplied() {
                syncApiConfigToPassiveScan();
            }

            @Override
            public void refreshPassiveScanSources() {
                AIAnalyzerTab.this.refreshPassiveScanSources();
            }

            @Override
            public void flashStatusMessage(String message) {
                SwingUtilities.invokeLater(() -> {
                    passiveScanStatusLabel.setText(message);
                    javax.swing.Timer timer = new javax.swing.Timer(3000, ev -> {
                        ((javax.swing.Timer) ev.getSource()).stop();
                        if (passiveScanStatusLabel.getText().equals(message)) {
                            passiveScanStatusLabel.setText("就绪");
                        }
                    });
                    timer.setRepeats(false);
                    timer.start();
                });
            }

            @Override
            public void setPromptTextForAllModes(String text) {
                String prompt = text != null ? text : "";
                if (passiveModePromptArea != null) passiveModePromptArea.setText(prompt);
                if (activeSessionWorkspace != null) {
                    for (ActiveAnalysisPanel p : activeSessionWorkspace.allPanels()) {
                        if (p.getPromptArea() != null) p.getPromptArea().setText(prompt);
                    }
                }
                if (activeAnalysisPanel != null && activeAnalysisPanel.getPromptArea() != null) {
                    activeAnalysisPanel.getPromptArea().setText(prompt);
                }
            }

            @Override
            public void onWorkplaceRootChanged(String workplaceRoot) {
                changeWorkplaceRoot(workplaceRoot == null || workplaceRoot.isBlank()
                        ? null : java.nio.file.Path.of(workplaceRoot));
            }

            @Override
            public String currentProjectDataDir() {
                return projectManager.current().dataDir().toString();
            }

            @Override
            public void releaseCurrentGraphFile() {
                projectManager.current().graph().releaseFile();
            }

            @Override
            public Runnable graphFileReleaserForCurrentProject() {
                ProjectContext ctx = projectManager.current();
                return () -> ctx.graph().releaseFile();
            }

            @Override
            public java.nio.file.Path currentAgentStateHome() {
                return projectManager.current().agentStateHome();
            }

            @Override
            public String currentProjectName() {
                return projectManager.current().project().name();
            }

            @Override
            public java.nio.file.Path currentChatHistoryFile() {
                return projectManager.current().chatHistoryFile();
            }

            @Override
            public String getUserPromptText() {
                // 按当前模式取对应输入框：主动模式的提示词此前既不被保存也不被恢复
                boolean passive = analysisModeComboBox == null
                        || MODE_PASSIVE.equals(analysisModeComboBox.getSelectedItem());
                if (!passive && activeAnalysisPanel != null && activeAnalysisPanel.getPromptArea() != null) {
                    return activeAnalysisPanel.getPromptArea().getText().trim();
                }
                return userPromptArea != null ? userPromptArea.getText().trim() : "";
            }

            @Override
            public void forEachActivePanel(java.util.function.Consumer<ActiveAnalysisPanel> action) {
                if (activeSessionWorkspace != null) {
                    for (ActiveAnalysisPanel p : activeSessionWorkspace.allPanels()) {
                        action.accept(p);
                    }
                } else if (activeAnalysisPanel != null) {
                    action.accept(activeAnalysisPanel);
                }
            }

            @Override
            public java.util.List<AgentApiClient> extraAgentClients() {
                return activeSessionWorkspace == null
                        ? java.util.List.of() : activeSessionWorkspace.allClients();
            }

            @Override
            public void reloadSessionsAfterPurge() {
                if (activeSessionWorkspace != null) {
                    activeSessionWorkspace.reloadForCurrentProject(projectManager.current());
                }
            }
        };
    }

    private JPanel createDebugLogTabPanel() {
        JPanel panel = new JPanel(new BorderLayout(8, 8));
        panel.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        JTextArea logArea = new JTextArea();
        logArea.setEditable(false);
        logArea.setLineWrap(false);
        logArea.setFont(createLogFont());

        JCheckBox enableDebugCheckBox = new JCheckBox("启用调试模式");
        enableDebugCheckBox.setToolTipText("启用后记录所有 Agent 事件、工具调用、模型交互的详细日志");
        enableDebugCheckBox.addActionListener(e -> {
            if (enableDebugCheckBox.isSelected()) {
                DebugContext.enable();
            } else {
                DebugContext.disable();
            }
        });

        JButton exportButton = new JButton("导出调试日志");
        exportButton.setToolTipText("将 DebugContext 事件日志导出到文件");
        exportButton.addActionListener(e -> {
            JFileChooser chooser = new JFileChooser();
            chooser.setSelectedFile(new java.io.File("burp-debug-log.txt"));
            if (chooser.showSaveDialog(panel) == JFileChooser.APPROVE_OPTION) {
                try {
                    DebugContext.dumpToFile(chooser.getSelectedFile());
                    api.logging().logToOutput("[Debug] 调试日志已导出到: " + chooser.getSelectedFile().getAbsolutePath());
                } catch (Exception ex) {
                    api.logging().logToError("[Debug] 导出调试日志失败: " + ex.getMessage());
                }
            }
        });

        JLabel eventCounterLabel = new JLabel("事件: 0");
        JButton refreshButton = new JButton("刷新");
        JButton clearButton = new JButton("清空");

        JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT));
        top.add(enableDebugCheckBox);
        top.add(exportButton);
        top.add(refreshButton);
        top.add(clearButton);
        top.add(eventCounterLabel);

        Runnable refresh = () -> {
            StringBuilder sb = new StringBuilder();
            String appLog = AppLogBuffer.snapshot();
            if (!appLog.isEmpty()) {
                sb.append("=== 应用日志 ===\n");
                sb.append(appLog);
                sb.append("\n\n");
            }
            if (DebugContext.isEnabled()) {
                sb.append("=== 调试事件 (DebugContext) ===\n");
                sb.append(DebugContext.snapshotText());
                eventCounterLabel.setText("事件: " + DebugContext.snapshot().size());
            } else {
                eventCounterLabel.setText("事件: -- (调试模式未启用)");
            }
            logArea.setText(sb.toString());
        };

        refreshButton.addActionListener(e -> refresh.run());
        clearButton.addActionListener(e -> {
            AppLogBuffer.clear();
            refresh.run();
        });

        Timer timer = new Timer(1500, e -> refresh.run());
        timer.start();
        refresh.run();

        panel.add(top, BorderLayout.NORTH);
        panel.add(new JScrollPane(logArea), BorderLayout.CENTER);
        return panel;
    }

    private JPanel createMcpTrafficTabPanel() {
        JPanel panel = new JPanel(new BorderLayout(8, 8));
        panel.setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        DefaultTableModel tableModel = new DefaultTableModel(
                new Object[]{"时间", "工具", "目标", "状态", "耗时"}, 0) {
            @Override public boolean isCellEditable(int row, int column) { return false; }
        };
        JTable trafficTable = new JTable(tableModel);
        trafficTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        trafficTable.setAutoCreateRowSorter(true);
        trafficTable.getColumnModel().getColumn(0).setPreferredWidth(80);
        trafficTable.getColumnModel().getColumn(1).setPreferredWidth(180);
        trafficTable.getColumnModel().getColumn(2).setPreferredWidth(420);
        trafficTable.getColumnModel().getColumn(3).setPreferredWidth(70);
        trafficTable.getColumnModel().getColumn(4).setPreferredWidth(80);

        HttpRequestEditor mcpRequestEditor = api.userInterface().createHttpRequestEditor();
        HttpResponseEditor mcpResponseEditor = api.userInterface().createHttpResponseEditor();
        JTextArea argsArea = new JTextArea();
        argsArea.setEditable(false);
        argsArea.setLineWrap(true);
        argsArea.setWrapStyleWord(true);
        argsArea.setFont(createLogFont());

        JTextArea rawResultArea = new JTextArea();
        rawResultArea.setEditable(false);
        rawResultArea.setLineWrap(true);
        rawResultArea.setWrapStyleWord(true);
        rawResultArea.setFont(createLogFont());

        JSplitPane messageSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT);
        messageSplit.setResizeWeight(0.5);
        messageSplit.setLeftComponent(mcpRequestEditor.uiComponent());
        messageSplit.setRightComponent(mcpResponseEditor.uiComponent());

        JTabbedPane detailTabs = new JTabbedPane();
        detailTabs.addTab("Request / Response", messageSplit);
        detailTabs.addTab("参数", new JScrollPane(argsArea));
        detailTabs.addTab("原始返回", new JScrollPane(rawResultArea));

        JSplitPane splitPane = new JSplitPane(JSplitPane.VERTICAL_SPLIT);
        splitPane.setResizeWeight(0.35);
        splitPane.setTopComponent(new JScrollPane(trafficTable));
        splitPane.setBottomComponent(detailTabs);

        JButton refreshButton = new JButton("刷新");
        JButton clearButton = new JButton("清空");
        JPanel top = new JPanel(new FlowLayout(FlowLayout.LEFT));
        top.add(refreshButton);
        top.add(clearButton);

        final List<AppLogBuffer.McpTrafficEntry>[] currentEntries = new List[]{new ArrayList<>()};
        Runnable showSelected = () -> {
            int viewRow = trafficTable.getSelectedRow();
            if (viewRow < 0) {
                mcpRequestEditor.setRequest(HttpRequest.httpRequest());
                mcpResponseEditor.setResponse(HttpResponse.httpResponse());
                argsArea.setText("");
                rawResultArea.setText("");
                return;
            }
            int modelRow = trafficTable.convertRowIndexToModel(viewRow);
            if (modelRow < 0 || modelRow >= currentEntries[0].size()) return;
            AppLogBuffer.McpTrafficEntry entry = currentEntries[0].get(modelRow);
            String request = entry.request() != null ? entry.request() : "";
            if (!request.isBlank()) {
                mcpRequestEditor.setRequest(HttpRequest.httpRequest(request));
            } else {
                mcpRequestEditor.setRequest(HttpRequest.httpRequest());
            }
            String response = extractHttpResponseForEditor(entry.response());
            if (!response.isBlank()) {
                try {
                    mcpResponseEditor.setResponse(HttpResponse.httpResponse(response));
                } catch (Exception ex) {
                    mcpResponseEditor.setResponse(HttpResponse.httpResponse());
                }
            } else {
                mcpResponseEditor.setResponse(HttpResponse.httpResponse());
            }
            argsArea.setText(entry.args() != null ? entry.args() : "");
            argsArea.setCaretPosition(0);
            rawResultArea.setText(entry.response() != null ? entry.response() : "");
            rawResultArea.setCaretPosition(0);
        };
        Runnable refresh = () -> {
            int selectedModelRow = -1;
            if (trafficTable.getSelectedRow() >= 0) {
                selectedModelRow = trafficTable.convertRowIndexToModel(trafficTable.getSelectedRow());
            }
            currentEntries[0] = AppLogBuffer.mcpTrafficEntriesSnapshot();
            tableModel.setRowCount(0);
            for (AppLogBuffer.McpTrafficEntry entry : currentEntries[0]) {
                tableModel.addRow(new Object[]{
                        entry.timestamp(),
                        entry.toolName(),
                        entry.target(),
                        entry.status(),
                        entry.duration()
                });
            }
            if (selectedModelRow >= 0 && selectedModelRow < tableModel.getRowCount()) {
                int viewRow = trafficTable.convertRowIndexToView(selectedModelRow);
                trafficTable.setRowSelectionInterval(viewRow, viewRow);
            } else if (tableModel.getRowCount() > 0 && trafficTable.getSelectedRow() < 0) {
                int last = trafficTable.convertRowIndexToView(tableModel.getRowCount() - 1);
                trafficTable.setRowSelectionInterval(last, last);
            }
            showSelected.run();
        };
        refreshButton.addActionListener(e -> refresh.run());
        clearButton.addActionListener(e -> {
            AppLogBuffer.clearMcpTraffic();
            refresh.run();
        });
        trafficTable.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) showSelected.run();
        });

        Timer timer = new Timer(1500, e -> refresh.run());
        timer.start();
        refresh.run();

        panel.add(top, BorderLayout.NORTH);
        panel.add(splitPane, BorderLayout.CENTER);
        return panel;
    }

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

    private String extractHttpResponseForEditor(String rawResult) {
        if (rawResult == null || rawResult.isBlank()) return "";
        String text = rawResult.replace("\\r\\n", "\r\n").replace("\\n", "\n");
        int httpStart = text.indexOf("HTTP/");
        if (httpStart < 0) {
            return "";
        }
        String response = text.substring(httpStart).trim();
        int fencedEnd = response.indexOf("\n```");
        if (fencedEnd > 0) {
            response = response.substring(0, fencedEnd).trim();
        }
        return response;
    }

    private JPanel createMainPanel() {
        JPanel mainPanel = new JPanel(new BorderLayout(10, 10));

        JPanel passiveScanControlPanel = createPassiveScanControlPanel();
        mainPanel.add(passiveScanControlPanel, BorderLayout.NORTH);

        JSplitPane passiveMainSplitPane = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT);
        passiveMainSplitPane.setDividerLocation(450);
        JPanel requestListPanel = createRequestListPanel();
        passiveMainSplitPane.setLeftComponent(requestListPanel);

        JSplitPane rightSplitPane = new JSplitPane(JSplitPane.VERTICAL_SPLIT);
        rightSplitPane.setDividerLocation(300);
        JPanel requestPanel = createRequestPanel();
        rightSplitPane.setTopComponent(requestPanel);
        JPanel passiveResultPanel = createResultPanel(true);
        rightSplitPane.setBottomComponent(passiveResultPanel);
        passiveMainSplitPane.setRightComponent(rightSplitPane);

        activeSessionWorkspace = new ActiveSessionWorkspace(api, passiveDataSource, new ActiveSessionWorkspace.Host() {
            @Override
            public void applyConfigToSession(AgentApiClient active, AgentApiClient organizer) {
                // 先把设置页当前 UI 配置推到主客户端，再以它为单一事实来源生成快照
                updateApiClientConfigForAnalysis();
                com.ai.analyzer.core.AgentConnectionConfig snapshot =
                        com.ai.analyzer.core.AgentConnectionConfig.from(apiClient.getConfig());
                if (active != null && active != apiClient) {
                    active.applySnapshot(snapshot);
                    if (preScanFilterManager != null) {
                        active.setPreScanFilterManager(preScanFilterManager);
                    }
                }
                if (organizer != null && organizer != organizerClient) {
                    organizer.applySnapshot(snapshot);
                    if (preScanFilterManager != null) {
                        organizer.setPreScanFilterManager(preScanFilterManager);
                    }
                }
            }

            @Override
            public boolean isAutoContinueEnabled() {
                return settingsPanel == null || settingsPanel.isOrganizerAutoContinue();
            }

            @Override
            public void setAutoContinueEnabled(boolean enabled) {
                if (settingsPanel != null) {
                    settingsPanel.setOrganizerAutoContinue(enabled);
                }
                // 其它已打开会话面板的 Loop 勾选框跟随（否则各面板显示不一致）
                if (activeSessionWorkspace != null) {
                    activeSessionWorkspace.syncLoopCheckboxes(enabled);
                }
            }

            @Override
            public int maxRounds() {
                return settingsPanel == null ? 0 : settingsPanel.getOrganizerMaxRounds();
            }

            @Override
            public void ensureActiveModeVisible() {
                // Loop 续跑必须回到主动模式，否则后台会话的输出会落在不可见的卡片里
                if (analysisModeComboBox != null
                        && !MODE_ACTIVE.equals(analysisModeComboBox.getSelectedItem())) {
                    analysisModeComboBox.setSelectedItem(MODE_ACTIVE);
                }
            }

            @Override
            public void onSelectedPanelChanged(ActiveAnalysisPanel panel) {
                activeAnalysisPanel = panel;
                if (settingsPanel != null) {
                    settingsPanel.setActiveAnalysisPanel(panel);
                }
                if (panel == null) {
                    return;
                }
                panel.setPlanModeSelected(apiClient.isEnablePlanMode());
                if (activeModeSelected) {
                    userPromptArea = panel.getPromptArea();
                    panel.setActiveMode(true, null);
                } else if (passiveModePromptArea != null) {
                    panel.setActiveMode(false, passiveModePromptArea);
                }
            }

            @Override
            public void onSelectedAnalysisStateChanged(boolean analyzing) {
                onAnalysisStateChanged(analyzing);
            }
        });

        centerModeCardLayout = new CardLayout();
        centerModeCardPanel = new JPanel(centerModeCardLayout);
        centerModeCardPanel.add(passiveMainSplitPane, CARD_PASSIVE);
        centerModeCardPanel.add(activeSessionWorkspace, CARD_ACTIVE);
        centerModeCardLayout.show(centerModeCardPanel, CARD_PASSIVE);
        // 按初始模式立即接线一次。switchAnalysisMode 原本只由模式 combo 的 action 触发，
        // 而 combo 是先 setSelectedItem 再 addActionListener，构造期不会触发 action；
        // 于是 activeAnalysisPanel.targetPane 一直是 null。「开始分析」按钮挂在 mainPanel
        // 上（两种模式都可见），用户在被动模式下点它就会让整条回复一帧都不渲染。
        switchAnalysisMode(MODE_PASSIVE);
        mainPanel.add(centerModeCardPanel, BorderLayout.CENTER);

        JPanel buttonPanel = createButtonPanel();
        mainPanel.add(buttonPanel, BorderLayout.SOUTH);

        initializePassiveScanManager();

        return mainPanel;
    }

    /** 读取当前勾选的流量来源；空集合由调用方回退 Proxy。 */
    private Set<ToolType> selectedPassiveSources() {
        Set<ToolType> sources = new LinkedHashSet<>();
        if (psSourceProxy != null && psSourceProxy.isSelected()) sources.add(ToolType.PROXY);
        if (psSourceRepeater != null && psSourceRepeater.isSelected()) sources.add(ToolType.REPEATER);
        if (psSourceScanner != null && psSourceScanner.isSelected()) sources.add(ToolType.SCANNER);
        if (psSourceIntruder != null && psSourceIntruder.isSelected()) sources.add(ToolType.INTRUDER);
        if (psSourceExtensions != null && psSourceExtensions.isSelected()) sources.add(ToolType.EXTENSIONS);
        return sources;
    }

    /** 勾选变化立即同步到 PassiveScanManager（一个都不勾时回到 Proxy）。 */
    private void applyPassiveScanSources() {
        if (updatingPassiveSourceChecks || passiveScanManager == null) return;
        Set<ToolType> sources = selectedPassiveSources();
        if (sources.isEmpty()) {
            updatingPassiveSourceChecks = true;
            if (psSourceProxy != null) psSourceProxy.setSelected(true);
            updatingPassiveSourceChecks = false;
            sources.add(ToolType.PROXY);
            api.logging().logToOutput("[PassiveScan] 未选择任何来源，已回到 Proxy");
        }
        passiveScanManager.setToolSources(sources);
    }

    /** 设置加载后按 PassiveScanManager 当前来源刷新勾选状态。 */
    void refreshPassiveScanSources() {
        if (psSourceProxy == null) return;
        Set<ToolType> sources = passiveScanManager != null
                ? passiveScanManager.getToolSources()
                : PassiveScanManager.parseToolSources("PROXY");
        updatingPassiveSourceChecks = true;
        try {
            psSourceProxy.setSelected(sources.contains(ToolType.PROXY));
            psSourceRepeater.setSelected(sources.contains(ToolType.REPEATER));
            psSourceScanner.setSelected(sources.contains(ToolType.SCANNER));
            psSourceIntruder.setSelected(sources.contains(ToolType.INTRUDER));
            psSourceExtensions.setSelected(sources.contains(ToolType.EXTENSIONS));
        } finally {
            updatingPassiveSourceChecks = false;
        }
    }

    private JPanel createPassiveScanControlPanel() {
        JPanel panel = new JPanel(new BorderLayout(5, 5));
        panel.setBorder(BorderFactory.createTitledBorder("设置"));

        JPanel topModePanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 4));
        topModePanel.add(new JLabel("模式:"));
        analysisModeComboBox = new JComboBox<>(new String[]{MODE_PASSIVE, MODE_ACTIVE});
        analysisModeComboBox.setSelectedItem(MODE_PASSIVE);
        analysisModeComboBox.addActionListener(e -> switchAnalysisMode((String) analysisModeComboBox.getSelectedItem()));
        topModePanel.add(analysisModeComboBox);
        panel.add(topModePanel, BorderLayout.NORTH);

        // 被动扫描控件压成一行，减少「设置」框高度
        JPanel controlRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 3));

        enablePassiveScanCheckBox = new JCheckBox("启用被动扫描", false);
        enablePassiveScanCheckBox.setToolTipText("勾选即开始监听流量并扫描；取消勾选即停止");
        enablePassiveScanCheckBox.addActionListener(e -> togglePassiveScan());
        controlRow.add(enablePassiveScanCheckBox);

        controlRow.add(new JLabel("线程数:"));
        SpinnerModel spinnerModel = new SpinnerNumberModel(5, 1, 50, 1);
        threadCountSpinner = new JSpinner(spinnerModel);
        threadCountSpinner.setPreferredSize(new Dimension(60, 25));
        threadCountSpinner.setToolTipText("消费者线程数（默认 5）；运行中修改会在下次启动生效");
        threadCountSpinner.addChangeListener(e -> {
            if (passiveScanManager != null) {
                passiveScanManager.setThreadCount((Integer) threadCountSpinner.getValue());
            }
        });
        controlRow.add(threadCountSpinner);

        JButton clearPassiveScanButton = new JButton("清空结果");
        clearPassiveScanButton.addActionListener(e -> clearPassiveScanResults());
        controlRow.add(clearPassiveScanButton);

        JButton resetTokenButton = new JButton("重置Token统计");
        resetTokenButton.setToolTipText("清零累计 Token 用量与预算状态（预算值本身保留）");
        resetTokenButton.addActionListener(e ->
                com.ai.analyzer.util.TokenUsageTracker.instance().reset());
        controlRow.add(resetTokenButton);

        auditQueueButton = new JButton("审计队列(0)");
        auditQueueButton.setToolTipText("被动扫描判定的高危结果自动进入待审计队列；点击一键对队列内全部目标发起 Burp 主动审计");
        auditQueueButton.setEnabled(false);
        auditQueueButton.addActionListener(e -> auditPendingQueue());
        controlRow.add(auditQueueButton);

        JPanel controlPanel = new JPanel(new BorderLayout());
        controlPanel.add(controlRow, BorderLayout.WEST);

        JPanel statusPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 5));
        passiveScanStatusLabel = new JLabel("就绪");
        passiveScanStatusLabel.setPreferredSize(new Dimension(200, 20));
        statusPanel.add(passiveScanStatusLabel);
        passiveScanProgressBar = new JProgressBar(0, 100);
        passiveScanProgressBar.setPreferredSize(new Dimension(150, 20));
        passiveScanProgressBar.setStringPainted(true);
        statusPanel.add(passiveScanProgressBar);
        tokenUsageLabel = new JLabel("Token: 0 次调用");
        tokenUsageLabel.setForeground(Color.DARK_GRAY);
        statusPanel.add(tokenUsageLabel);

        JPanel passiveModeControlLine = new JPanel(new BorderLayout());
        passiveModeControlLine.add(controlPanel, BorderLayout.WEST);
        passiveModeControlLine.add(statusPanel, BorderLayout.EAST);

        // 流量来源：哪些 Burp 工具的请求进入被动扫描（默认仅 Proxy）
        JPanel sourceRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        JLabel sourceLabel = new JLabel("流量来源:");
        UIStyles.setFont(sourceLabel, 12f, Font.PLAIN);
        sourceRow.add(sourceLabel);
        psSourceProxy = new JCheckBox("Proxy", true);
        psSourceProxy.setToolTipText("浏览器经 Burp Proxy 的流量（默认）");
        psSourceRepeater = new JCheckBox("Repeater", false);
        psSourceRepeater.setToolTipText("Repeater 每次发送的请求也进入被动扫描");
        psSourceScanner = new JCheckBox("Scanner/Crawler", false);
        psSourceScanner.setToolTipText("Burp 爬虫（Crawler）与 Scanner 流量；量可能较大");
        psSourceIntruder = new JCheckBox("Intruder", false);
        psSourceIntruder.setToolTipText("Intruder 爆破流量；量很大，建议仅在低速率任务时开启");
        psSourceExtensions = new JCheckBox("Extensions", false);
        psSourceExtensions.setToolTipText("其他扩展（含本插件工具）发出的请求；可能形成分析循环，谨慎开启");
        for (JCheckBox box : List.of(psSourceProxy, psSourceRepeater, psSourceScanner,
                psSourceIntruder, psSourceExtensions)) {
            box.setFocusable(false);
            UIStyles.setFont(box, 12f, Font.PLAIN);
            box.addActionListener(e -> applyPassiveScanSources());
            sourceRow.add(box);
        }
        passiveModeControlLine.add(sourceRow, BorderLayout.SOUTH);

        CardLayout controlDetailCard = new CardLayout();
        passiveControlDetailsPanel = new JPanel(controlDetailCard);
        passiveControlDetailsPanel.add(passiveModeControlLine, CARD_PASSIVE);
        JPanel activeHintPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 5));
        JLabel activeHintLabel = new JLabel("主动模式无需扫描控制项，直接在下方输入框对话 / 粘贴报文 / 批量分析");
        activeHintLabel.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        activeHintLabel.setForeground(new Color(0x666666));
        activeHintPanel.add(activeHintLabel);
        passiveControlDetailsPanel.add(activeHintPanel, CARD_ACTIVE);
        controlDetailCard.show(passiveControlDetailsPanel, CARD_PASSIVE);
        panel.add(passiveControlDetailsPanel, BorderLayout.CENTER);

        return panel;
    }

    private void initializePassiveScanManager() {
        passiveScanManager = new PassiveScanManager(api);
        passiveScanManager.setThreadCount((Integer) threadCountSpinner.getValue());
        refreshPassiveScanSources();

        passiveScanManager.setOnResultUpdated(result -> {
            SwingUtilities.invokeLater(() -> updatePassiveScanTable(result));
        });

        // 入队回调此前从未注册：低流量下要等会话批次窗口（默认 30s）到期才会出现第一行，
        // 看起来像“被动扫描什么都没做”。入队即插行（状态=等待中），用户能立刻看到流量被接收。
        passiveScanManager.setOnNewRequestQueued(result -> {
            SwingUtilities.invokeLater(() -> updatePassiveScanTable(result));
        });

        passiveScanManager.setOnStatusChanged(status -> {
            SwingUtilities.invokeLater(() -> {
                passiveScanStatusLabel.setText(status);
                boolean running = passiveScanManager.isRunning();
                // 保持开关与实际运行状态一致（例如启动失败或外部停止），不触发 action 递归
                if (enablePassiveScanCheckBox.isSelected() != running) {
                    updatingPassiveScanToggle = true;
                    enablePassiveScanCheckBox.setSelected(running);
                    updatingPassiveScanToggle = false;
                }
            });
        });

        passiveScanManager.setOnProgressChanged(progress -> {
            SwingUtilities.invokeLater(() -> passiveScanProgressBar.setValue(progress));
        });

        activeAuditManager = new com.ai.analyzer.scan.active.ActiveAuditManager(api.scanner());
        activeAuditManager.setOnIssueFound(issue ->
                SwingUtilities.invokeLater(() -> passiveScanManager.addAuditIssue(issue)));
        activeAuditManager.setOnStatusChanged(status ->
                SwingUtilities.invokeLater(() -> passiveScanStatusLabel.setText(status)));

        passiveScanManager.setOnHighRiskResult(result ->
                activeAuditManager.queueForAudit(result.getRequestResponse()));
        activeAuditManager.setOnQueueChanged(() ->
                SwingUtilities.invokeLater(() -> {
                    int size = activeAuditManager.pendingQueueSize();
                    auditQueueButton.setText("审计队列(" + size + ")");
                    auditQueueButton.setEnabled(size > 0);
                }));
        refreshAuditQueueButton();

        com.ai.analyzer.util.TokenUsageTracker.instance().setListener(snapshot ->
                SwingUtilities.invokeLater(() -> updateTokenUsageLabel(snapshot)));
        updateTokenUsageLabel(com.ai.analyzer.util.TokenUsageTracker.instance().snapshot());

        passiveScanManager.setOnStreamingChunk((resultId, chunk) -> {
            if (resultId == null || chunk == null || chunk.isEmpty()) return;
            // 增量文本先按 id 累积，无论当前选中哪一行都不丢
            StringBuilder buf = pscanStreamBuffers.computeIfAbsent(resultId, k -> new StringBuilder());
            synchronized (buf) {
                if (buf.length() > MAX_STREAM_BUFFER_CHARS) {
                    buf.delete(0, buf.length() - MAX_STREAM_BUFFER_CHARS);
                }
                buf.append(chunk);
            }
            SwingUtilities.invokeLater(() -> renderPscanStream(resultId));
        });

        syncApiConfigToPassiveScan();
    }

    /**
     * 把某个结果 id 的流式文本渲染到结果面板——仅当该 id 正是当前选中行时才渲染。
     *
     * <p>节流策略：距上次完整 Markdown 快照超过 2s 时做一次全量快照渲染；否则只把新增部分
     * 以纯文本追加，避免 Markdown 解析拖慢流式输出。{@code pscanRenderedLen} 按 id 记录已写入
     * 长度，因此切换行再切回来能正确续写而不会重复或串行。
     */
    private void renderPscanStream(int resultId) {
        if (passiveScanResultPane == null || passiveScanTable == null) return;
        // 主动分析期间两者共用 passiveScanResultPane：主动侧的增量渲染会删除其后内容，
        // 被动侧若继续写入会互相抹除。继续攒缓冲，等主动分析结束后再整体重绘。
        if (activeAnalysisRunning) return;
        Integer selectedId = getSelectedPassiveScanId();
        if (selectedId == null || selectedId.intValue() != resultId) return;

        StringBuilder buf = pscanStreamBuffers.get(resultId);
        if (buf == null) return;
        String snapshot;
        synchronized (buf) {
            snapshot = buf.toString();
        }
        if (snapshot.isEmpty()) return;

        long now = System.currentTimeMillis();
        boolean needSnapshot = now - pscanMdTime[0] >= PSCAN_MD_MS || !pscanSnapshotDone.contains(resultId);
        if (needSnapshot) {
            pscanMdTime[0] = now;
            pscanPlainTime[0] = now;
            pscanRenderedLen.put(resultId, snapshot.length());
            pscanSnapshotDone.add(resultId);
            try {
                MarkdownRenderer.appendMarkdownStreaming(passiveScanResultPane, snapshot, 0);
                if (isPassiveResultPaneAtBottom()) {
                    passiveScanResultPane.setCaretPosition(passiveScanResultPane.getStyledDocument().getLength());
                }
            } catch (Exception e) {
                passiveScanResultPane.setText(snapshot);
            }
            return;
        }

        if (now - pscanPlainTime[0] < PSCAN_PLAIN_MS) return;
        pscanPlainTime[0] = now;

        try {
            int start = pscanRenderedLen.getOrDefault(resultId, 0);
            if (start > snapshot.length()) start = 0;
            String newText = snapshot.substring(start);
            pscanRenderedLen.put(resultId, snapshot.length());
            if (newText.isEmpty()) return;

            StyledDocument doc = passiveScanResultPane.getStyledDocument();
            javax.swing.text.Style plain = doc.getStyle("pscan_streaming");
            if (plain == null) {
                plain = doc.addStyle("pscan_streaming", null);
                javax.swing.text.StyleConstants.setFontFamily(plain, "Microsoft YaHei");
                javax.swing.text.StyleConstants.setFontSize(plain, 13);
                Color fg = UIManager.getColor("TextArea.foreground");
                if (fg != null) javax.swing.text.StyleConstants.setForeground(plain, fg);
            }
            doc.insertString(doc.getLength(), newText, plain);
            if (isPassiveResultPaneAtBottom()) {
                passiveScanResultPane.setCaretPosition(doc.getLength());
            }
        } catch (Exception e) {
            try {
                passiveScanResultPane.setText(snapshot);
            } catch (Exception ex) {
                api.logging().logToError("流式输出失败: " + ex.getMessage());
            }
        }
    }

    /** 取当前选中行的结果 id；无选中返回 null。 */
    private Integer getSelectedPassiveScanId() {
        if (passiveScanTable == null || passiveScanTableModel == null) return null;
        int viewRow = passiveScanTable.getSelectedRow();
        if (viewRow < 0) return null;
        int modelRow = passiveScanTable.convertRowIndexToModel(viewRow);
        if (modelRow < 0 || modelRow >= passiveScanTableModel.getRowCount()) return null;
        return (Integer) passiveScanTableModel.getValueAt(modelRow, 0);
    }

    /**
     * 选中指定结果 id 所在行（按视图行定位，兼容已排序的表格）。
     * 用于手动添加请求后立刻把焦点切过去，否则流式输出无处显示。
     */
    private void selectPassiveScanRow(int resultId) {
        if (passiveScanTable == null || passiveScanTableModel == null) return;
        for (int modelRow = 0; modelRow < passiveScanTableModel.getRowCount(); modelRow++) {
            Object idObj = passiveScanTableModel.getValueAt(modelRow, 0);
            if (idObj instanceof Integer id && id == resultId) {
                int viewRow = passiveScanTable.convertRowIndexToView(modelRow);
                if (viewRow >= 0) {
                    passiveScanTable.setRowSelectionInterval(viewRow, viewRow);
                    passiveScanTable.scrollRectToVisible(passiveScanTable.getCellRect(viewRow, 0, true));
                }
                return;
            }
        }
    }

    /** 释放某个结果 id 的流式缓冲（分析完成、结果已落到 ScanResult 后调用）。 */
    private void discardPscanStreamBuffer(int resultId) {
        pscanStreamBuffers.remove(resultId);
        pscanRenderedLen.remove(resultId);
        pscanSnapshotDone.remove(resultId);
    }

    private void syncApiConfigToPassiveScan() {
        if (settingsPanel != null) {
            settingsPanel.syncApiConfigToAgents();
        }
        if (passiveScanManager != null && passiveScanManager.getApiClient() != null) {
            // 快照式统一分发：与 SettingsPanel.applySnapshot 同一实现，杜绝手抄漂移
            passiveScanManager.getApiClient().applySnapshot(
                    com.ai.analyzer.core.AgentConnectionConfig.from(apiClient.getConfig()));
        }
    }

    /**
     * 被动扫描结果面板是否已滚到底部。
     *
     * <p>这里刻意不使用共享的 {@code resultScrollPane}/{@code resultTextPane}：
     * 后者在切到主动模式后会改指主动分析面板，被动扫描若复用它，
     * 自动跟随滚动判断的将是另一个面板的位置。
     */
    private boolean isPassiveResultPaneAtBottom() {
        if (passiveScanScrollPane == null) return false;
        JScrollBar vbar = passiveScanScrollPane.getVerticalScrollBar();
        return vbar.getMaximum() - vbar.getValue() - vbar.getVisibleAmount() < 80;
    }

    /** 单一开关：勾选即启动被动扫描，取消勾选即停止。 */
    private void togglePassiveScan() {
        if (updatingPassiveScanToggle) return;
        if (enablePassiveScanCheckBox.isSelected()) {
            if (!startPassiveScan()) {
                updatingPassiveScanToggle = true;
                enablePassiveScanCheckBox.setSelected(false);
                updatingPassiveScanToggle = false;
            }
        } else {
            stopPassiveScan();
        }
    }

    private boolean startPassiveScan() {
        if (passiveScanManager == null) {
            return false;
        }
        // 配置同步/过滤应用也放进 try：任何一个 setter 抛异常（如解析坏配置）
        // 都要走到 catch 的补偿逻辑，否则勾选框亮着但什么都没启动
        try {
            syncApiConfigToPassiveScan();
            settingsPanel.applyPassiveScanFilters();
            passiveScanManager.startPassiveScan();
            return passiveScanManager.isRunning();
        } catch (Exception e) {
            passiveScanStatusLabel.setText("启动失败: " + e.getMessage());
            api.logging().logToError("[PassiveScan] 启动失败: " + e.getMessage());
            return false;
        }
    }

    private void stopPassiveScan() {
        if (passiveScanManager != null) {
            passiveScanManager.stopPassiveScan();
        }
    }

    private void clearPassiveScanResults() {
        // 只清当前项目的结果，其他项目的后台扫描结果保留
        passiveScanManager.clearResults(projectManager.current());
        passiveScanTableModel.setRowCount(0);
        passiveScanProgressBar.setValue(0);
        passiveScanStatusLabel.setText("就绪");
        // 结果 id 会被 clearResults 从 1 重新分配；不清理缓冲会让新结果复用旧 id 的文本
        pscanStreamBuffers.clear();
        pscanRenderedLen.clear();
        pscanSnapshotDone.clear();
        pscanMdTime[0] = 0L;
        pscanPlainTime[0] = 0L;
        if (passiveScanResultPane != null) {
            passiveScanResultPane.setText("");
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

    private void updateTokenUsageLabel(com.ai.analyzer.util.TokenUsageTracker.UsageSnapshot snapshot) {
        if (tokenUsageLabel == null) return;
        String text = "Token: " + snapshot.summary();
        if (snapshot.budgetTokens() > 0) {
            text += " / 预算 " + snapshot.budgetTokens();
            if (snapshot.overBudget()) {
                text += " ⛔已用尽";
                tokenUsageLabel.setForeground(Color.RED);
            } else {
                tokenUsageLabel.setForeground(Color.DARK_GRAY);
            }
        } else {
            tokenUsageLabel.setForeground(Color.DARK_GRAY);
        }
        tokenUsageLabel.setText(text);
    }

    private void auditPendingQueue() {
        if (activeAuditManager == null) {
            return;
        }
        activeAuditManager.auditPendingQueue();
    }

    private void refreshAuditQueueButton() {
        if (auditQueueButton == null || activeAuditManager == null) return;
        int size = activeAuditManager.pendingQueueSize();
        auditQueueButton.setText("审计队列(" + size + ")");
        auditQueueButton.setEnabled(size > 0);
    }

    private void updatePassiveScanTable(ScanResult result) {
        // 其他项目的后台结果不显示；切回该项目时由 rebuildPassiveScanTable 重新列出
        if (result.getProject() != null && result.getProject() != projectManager.current()) return;
        int existingRow = -1;
        for (int i = 0; i < passiveScanTableModel.getRowCount(); i++) {
            Integer id = (Integer) passiveScanTableModel.getValueAt(i, 0);
            if (id != null && id == result.getId()) {
                existingRow = i;
                break;
            }
        }

        Object[] rowData = {
            result.getId(),
            result.getMethod(),
            result.getShortUrl(),
            result.getFormattedTimestamp(),
            result.hasResponse() ? "是" : "否",
            result.getRiskLevel().getDisplayName(),
            result.getStatus().getDisplayName()
        };

        if (existingRow >= 0) {
            for (int i = 0; i < rowData.length; i++) {
                passiveScanTableModel.setValueAt(rowData[i], existingRow, i);
            }
        } else {
            passiveScanTableModel.addRow(rowData);
            // 第一行自动选中：否则结果面板一直空白，看起来像“扫描没反应”
            if (passiveScanTable.getSelectedRow() < 0) {
                int viewRow = passiveScanTable.convertRowIndexToView(passiveScanTableModel.getRowCount() - 1);
                if (viewRow >= 0) {
                    passiveScanTable.setRowSelectionInterval(viewRow, viewRow);
                }
            }
        }

        // 结果定稿后立刻释放流式缓冲：之前只有点开该行才会释放，
        // 长时间扫描会堆积 N×512KB，且清空后 id 复用会串流。
        boolean finalized = result.getAnalysisResult() != null
                || result.getErrorMessage() != null
                || (result.getStatus() != ScanResult.ScanStatus.PENDING
                    && result.getStatus() != ScanResult.ScanStatus.SCANNING);
        if (finalized) {
            discardPscanStreamBuffer(result.getId());
        }
    }

    private JPanel createRequestListPanel() {
        JPanel panel = new JPanel(new BorderLayout());
        panel.setBorder(BorderFactory.createTitledBorder("请求列表（被动扫描）"));

        String[] columnNames = {"ID", "方法", "URL", "时间", "有响应", "风险等级", "状态"};
        passiveScanTableModel = new DefaultTableModel(columnNames, 0) {
            @Override
            public boolean isCellEditable(int row, int column) {
                return false;
            }

            @Override
            public Class<?> getColumnClass(int columnIndex) {
                if (columnIndex == 0) return Integer.class;
                return String.class;
            }
        };

        passiveScanTable = new JTable(passiveScanTableModel);
        passiveScanTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        passiveScanTable.setAutoCreateRowSorter(true);

        passiveScanTable.getColumnModel().getColumn(0).setPreferredWidth(40);
        passiveScanTable.getColumnModel().getColumn(0).setMaxWidth(50);
        passiveScanTable.getColumnModel().getColumn(1).setPreferredWidth(50);
        passiveScanTable.getColumnModel().getColumn(1).setMaxWidth(60);
        passiveScanTable.getColumnModel().getColumn(2).setPreferredWidth(200);
        passiveScanTable.getColumnModel().getColumn(3).setPreferredWidth(60);
        passiveScanTable.getColumnModel().getColumn(3).setMaxWidth(70);
        passiveScanTable.getColumnModel().getColumn(4).setPreferredWidth(50);
        passiveScanTable.getColumnModel().getColumn(4).setMaxWidth(60);
        passiveScanTable.getColumnModel().getColumn(5).setPreferredWidth(60);
        passiveScanTable.getColumnModel().getColumn(5).setMaxWidth(70);
        passiveScanTable.getColumnModel().getColumn(6).setPreferredWidth(60);
        passiveScanTable.getColumnModel().getColumn(6).setMaxWidth(70);

        passiveScanTable.getColumnModel().getColumn(5).setCellRenderer(new RiskLevelCellRenderer());

        passiveScanTable.getSelectionModel().addListSelectionListener(e -> {
            if (e.getValueIsAdjusting()) return;
            Integer id = getSelectedPassiveScanId();
            if (id != null && passiveScanManager != null) {
                ScanResult result = passiveScanManager.getResultById(id);
                if (result != null) {
                    updateSkipButtonState(result);
                    // 优先显示该行已累积的流式文本（分析中）；否则回落到 ScanResult 里的最终结果。
                    // 这样切换行不会把不同请求的输出混在一起。
                    StringBuilder buf = pscanStreamBuffers.get(id);
                    if (buf != null && buf.length() > 0 && result.getAnalysisResult() == null
                            && result.getStatus() != ScanResult.ScanStatus.SKIPPED) {
                        passiveScanResultPane.setText("");
                        // 面板刚被清空，已渲染长度必须归零，否则增量分支只补差异，前缀永久丢失
                        pscanRenderedLen.remove(id);
                        pscanSnapshotDone.remove(id);
                        renderPscanStream(id);
                    } else {
                        displayScanResult(result);
                    }
                } else {
                    updateSkipButtonState(null);
                }
            } else {
                clearHttpEditors();
                passiveScanResultPane.setText("");
                updateSkipButtonState(null);
            }
        });

        JScrollPane scrollPane = new JScrollPane(passiveScanTable);
        panel.add(scrollPane, BorderLayout.CENTER);

        JPanel requestListButtonPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 5, 5));
        deleteRequestButton = new JButton("删除选中");
        clearAllRequestsButton = new JButton("清空所有");
        skipScanButton = new JButton("跳过扫描");
        skipScanButton.setToolTipText("跳过选中报文：等待中的不再发起分析；扫描中的停止输出并标记为已跳过");
        skipScanButton.setEnabled(false);

        deleteRequestButton.addActionListener(e -> deleteSelectedPassiveScanResult());
        clearAllRequestsButton.addActionListener(e -> clearPassiveScanResults());
        skipScanButton.addActionListener(e -> skipSelectedPassiveScanResult());

        requestListButtonPanel.add(skipScanButton);
        requestListButtonPanel.add(deleteRequestButton);
        requestListButtonPanel.add(clearAllRequestsButton);

        JButton showStatsButton = new JButton("统计信息");
        showStatsButton.addActionListener(e -> showPassiveScanStats());
        requestListButtonPanel.add(showStatsButton);

        panel.add(requestListButtonPanel, BorderLayout.SOUTH);

        return panel;
    }

    private class RiskLevelCellRenderer extends DefaultTableCellRenderer {
        @Override
        public Component getTableCellRendererComponent(JTable table, Object value,
                boolean isSelected, boolean hasFocus, int row, int column) {
            Component c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column);

            String riskLevel = value != null ? value.toString() : "";

            if (!isSelected) {
                switch (riskLevel) {
                    case "严重":
                        c.setBackground(new Color(255, 100, 100));
                        c.setForeground(Color.WHITE);
                        break;
                    case "高":
                        c.setBackground(new Color(255, 165, 0));
                        c.setForeground(Color.BLACK);
                        break;
                    case "中":
                        c.setBackground(new Color(100, 149, 237));
                        c.setForeground(Color.WHITE);
                        break;
                    case "低":
                        c.setBackground(new Color(144, 238, 144));
                        c.setForeground(Color.BLACK);
                        break;
                    case "信息":
                        c.setBackground(new Color(200, 200, 200));
                        c.setForeground(Color.BLACK);
                        break;
                    default:
                        c.setBackground(Color.WHITE);
                        c.setForeground(Color.BLACK);
                        break;
                }
            }

            setHorizontalAlignment(CENTER);
            return c;
        }
    }

    private void displayScanResult(ScanResult result) {
        HttpRequestResponse requestResponse = result.getRequestResponse();
        if (requestResponse != null) {
            if (requestResponse.request() != null) {
                requestEditor.setRequest(requestResponse.request());
            } else {
                requestEditor.setRequest(HttpRequest.httpRequest());
            }

            if (requestResponse.response() != null) {
                responseEditor.setResponse(requestResponse.response());
            } else {
                responseEditor.setResponse(HttpResponse.httpResponse());
            }
        }

        String analysisResult = result.getAnalysisResult();
        if (result.getStatus() == ScanResult.ScanStatus.SKIPPED) {
            discardPscanStreamBuffer(result.getId());
            String reason = result.getSkipReason();
            passiveScanResultPane.setText("已跳过该包的扫描"
                    + (reason != null && !reason.isBlank() ? "（" + reason + "）" : "")
                    + "。\n该报文不会进入 AI 分析流程。");
        } else if (analysisResult != null && !analysisResult.isEmpty()) {
            // 结果已定稿，释放该行的流式中间缓冲
            discardPscanStreamBuffer(result.getId());
            try {
                passiveScanResultPane.setText("");
                MarkdownRenderer.appendMarkdown(passiveScanResultPane, analysisResult);
            } catch (Exception e) {
                passiveScanResultPane.setText(analysisResult);
            }
        } else if (result.getErrorMessage() != null) {
            discardPscanStreamBuffer(result.getId());
            passiveScanResultPane.setText("扫描错误: " + result.getErrorMessage());
        } else if (result.getStatus() == ScanResult.ScanStatus.SCANNING) {
            passiveScanResultPane.setText("正在分析中，请稍候...\n\n");
        } else {
            passiveScanResultPane.setText("状态: " + result.getStatus().getDisplayName());
        }
    }

    private void deleteSelectedPassiveScanResult() {
        int viewRow = passiveScanTable.getSelectedRow();
        if (viewRow >= 0) {
            int modelRow = passiveScanTable.convertRowIndexToModel(viewRow);
            // 先取出 id 释放其流式缓冲，再删行
            Object idObj = passiveScanTableModel.getValueAt(modelRow, 0);
            if (idObj instanceof Integer id) {
                discardPscanStreamBuffer(id);
                // 只删表格行不够：后续 onResultUpdated 会把该 id 的行重新加回来
                if (passiveScanManager != null) {
                    passiveScanManager.removeResult(id);
                }
            }
            passiveScanTableModel.removeRow(modelRow);
            clearHttpEditors();
            // 必须清被动面板：resultTextPane 在主动模式下指向主动分析面板，
            // 用它会把主动模式的输出一起抹掉
            if (passiveScanResultPane != null) {
                passiveScanResultPane.setText("");
            }
        }
    }

    private void skipSelectedPassiveScanResult() {
        Integer id = getSelectedPassiveScanId();
        if (id == null || passiveScanManager == null) {
            return;
        }
        if (!passiveScanManager.skipResult(id)) {
            return;
        }
        discardPscanStreamBuffer(id);
        ScanResult result = passiveScanManager.getResultById(id);
        if (result != null) {
            updatePassiveScanTable(result);
            updateSkipButtonState(result);
            displayScanResult(result);
        }
    }

    private void updateSkipButtonState(ScanResult result) {
        if (skipScanButton == null) return;
        boolean skippable = result != null
                && (result.getStatus() == ScanResult.ScanStatus.PENDING
                    || result.getStatus() == ScanResult.ScanStatus.SCANNING);
        skipScanButton.setEnabled(skippable);
        skipScanButton.setToolTipText(skippable
                ? "跳过选中报文：等待中的不再发起分析；扫描中的停止输出并标记为已跳过"
                : "仅「等待中」或「扫描中」的结果可以跳过");
    }

    private void showPassiveScanStats() {        if (passiveScanManager == null) return;

        Map<ScanResult.RiskLevel, Integer> stats = passiveScanManager.getStatsByRiskLevel();
        // 注：统计为全部项目合计

        StringBuilder sb = new StringBuilder();
        sb.append("被动扫描统计\n");
        sb.append("================\n\n");
        sb.append("总扫描数: ").append(passiveScanManager.getTotalCount()).append("\n");
        sb.append("已完成: ").append(passiveScanManager.getCompletedCount()).append("\n\n");
        sb.append("风险分布:\n");
        sb.append("  严重: ").append(stats.get(ScanResult.RiskLevel.CRITICAL)).append("\n");
        sb.append("  高: ").append(stats.get(ScanResult.RiskLevel.HIGH)).append("\n");
        sb.append("  中: ").append(stats.get(ScanResult.RiskLevel.MEDIUM)).append("\n");
        sb.append("  低: ").append(stats.get(ScanResult.RiskLevel.LOW)).append("\n");
        sb.append("  信息: ").append(stats.get(ScanResult.RiskLevel.INFO)).append("\n");
        sb.append("  无: ").append(stats.get(ScanResult.RiskLevel.NONE)).append("\n");

        JOptionPane.showMessageDialog(this, sb.toString(), "扫描统计", JOptionPane.INFORMATION_MESSAGE);
    }

    private JPanel createRequestPanel() {
        JPanel panel = new JPanel(new BorderLayout());
        panel.setBorder(BorderFactory.createTitledBorder("HTTP请求和响应"));

        JSplitPane splitPane = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT);
        splitPane.setDividerLocation(400);

        JPanel requestPanel = new JPanel(new BorderLayout());
        requestPanel.setBorder(BorderFactory.createTitledBorder("HTTP请求"));
        requestPanel.add(requestEditor.uiComponent(), BorderLayout.CENTER);

        JPanel responsePanel = new JPanel(new BorderLayout());
        responsePanel.setBorder(BorderFactory.createTitledBorder("HTTP响应"));
        responsePanel.add(responseEditor.uiComponent(), BorderLayout.CENTER);

        splitPane.setLeftComponent(requestPanel);
        splitPane.setRightComponent(responsePanel);

        panel.add(splitPane, BorderLayout.CENTER);

        return panel;
    }

    private JPanel createResultPanel(boolean passiveMode) {
        JPanel panel = new JPanel(new BorderLayout());
        panel.setBorder(BorderFactory.createTitledBorder("AI分析结果"));

        JTextPane localResultTextPane = new JTextPane() {
            @Override
            public boolean getScrollableTracksViewportWidth() {
                return true;
            }
        };
        localResultTextPane.setEditable(false);
        localResultTextPane.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        localResultTextPane.setContentType("text/plain");
        applyEditorTheme(localResultTextPane);
        JScrollPane resultScrollPane = new JScrollPane(localResultTextPane);
        resultScrollPane.setHorizontalScrollBarPolicy(JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        // 被动扫描侧自用的滚动条。不要把被动面板的滚动条挂到共享字段上：
        // resultTextPane 会在切到主动模式后改指主动分析面板，两者会错配。
        this.passiveScanScrollPane = resultScrollPane;

        JPanel promptPanel = new JPanel(new BorderLayout());
        promptPanel.setBorder(BorderFactory.createTitledBorder("分析提示词"));
        JTextArea localPromptArea = new JTextArea(3, 50);
        localPromptArea.setLineWrap(true);
        localPromptArea.setWrapStyleWord(true);
        localPromptArea.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        applyEditorTheme(localPromptArea);
        localPromptArea.setText("请分析这个请求中可能存在的安全漏洞，并给出渗透测试建议");
        JScrollPane promptScrollPane = new JScrollPane(localPromptArea);
        promptPanel.add(promptScrollPane, BorderLayout.CENTER);

        // “AI分析结果” 与 “分析提示词”区：垂直 JSplitPane，拖拽分隔条自由调节上下大小
        JSplitPane resultPromptSplit = new JSplitPane(JSplitPane.VERTICAL_SPLIT, resultScrollPane, promptPanel);
        resultPromptSplit.setResizeWeight(0.75);
        resultPromptSplit.setContinuousLayout(true);
        resultPromptSplit.setOneTouchExpandable(true);
        panel.add(resultPromptSplit, BorderLayout.CENTER);

        passiveScanResultPane = localResultTextPane;
        passiveModePromptArea = localPromptArea;
        resultTextPane = localResultTextPane;
        userPromptArea = localPromptArea;

        return panel;
    }

    private JPanel createButtonPanel() {
        JPanel panel = new JPanel(new BorderLayout(5, 5));

        JPanel buttonPanel = new JPanel(new FlowLayout(FlowLayout.CENTER, 10, 5));
        JButton newSessionButton = new JButton("＋ 新会话");
        newSessionButton.setToolTipText("新开一个可并行运行的会话（原会话保留在左侧列表中，可随时切回）");
        newSessionButton.addActionListener(e -> {
            if (activeSessionWorkspace != null) {
                activeSessionWorkspace.newSession();
            }
        });
        analyzeButton = new JButton("开始分析");
        clearButton = new JButton("清空结果");
        stopButton = new JButton("停止");

        analyzeButton.addActionListener(e -> performAnalysis());
        clearButton.addActionListener(e -> clearResults());
        stopButton.addActionListener(e -> stopAnalysis());

        stopButton.setEnabled(false);

        buttonPanel.add(newSessionButton);
        buttonPanel.add(analyzeButton);
        buttonPanel.add(clearButton);
        buttonPanel.add(stopButton);

        panel.add(buttonPanel, BorderLayout.EAST);

        return panel;
    }

    private void switchAnalysisMode(String selectedMode) {
        boolean active = MODE_ACTIVE.equals(selectedMode);
        activeModeSelected = active;
        if (centerModeCardLayout != null && centerModeCardPanel != null) {
            centerModeCardLayout.show(centerModeCardPanel, active ? CARD_ACTIVE : CARD_PASSIVE);
        }
        if (passiveControlDetailsPanel != null && passiveControlDetailsPanel.getLayout() instanceof CardLayout) {
            ((CardLayout) passiveControlDetailsPanel.getLayout()).show(passiveControlDetailsPanel, active ? CARD_ACTIVE : CARD_PASSIVE);
        }
        // 主动模式下收起被动扫描控制区（CardLayout 仍按最大子卡尺寸计算，空卡会导致「设置」框留白过大）
        if (passiveControlDetailsPanel != null) {
            passiveControlDetailsPanel.setVisible(!active);
        }
        if (active) {
            ActiveAnalysisPanel panel = activeSessionWorkspace == null
                    ? null : activeSessionWorkspace.selectedPanel();
            if (panel != null) {
                userPromptArea = panel.getPromptArea();
                panel.setActiveMode(true, null);
            }
        } else {
            resultTextPane = passiveScanResultPane;
            userPromptArea = passiveModePromptArea;
            ActiveAnalysisPanel panel = activeSessionWorkspace == null
                    ? null : activeSessionWorkspace.selectedPanel();
            if (panel != null) {
                panel.setActiveMode(false, passiveModePromptArea);
            }
        }
        revalidate();
        repaint();
    }

    private void updateApiClientConfigForAnalysis() {
        apiClient.setApiProvider(settingsPanel.getApiProvider());
        apiClient.setApiUrl(settingsPanel.getApiUrl());
        apiClient.setApiKey(settingsPanel.getApiKey());
        apiClient.setModel(settingsPanel.getModel());
        apiClient.setCustomParameters(settingsPanel.getCustomParameters());
        apiClient.setMaxTokens(settingsPanel.getMaxTokens());
        apiClient.setThinkingEffort(settingsPanel.getThinkingEffort());
        com.ai.analyzer.util.TokenUsageTracker.instance().setBudget(parseTokenBudget(settingsPanel.getTokenBudget()));
        apiClient.setEnableSearch(settingsPanel.isSearchEnabled());
        if (settingsPanel != null) {
            settingsPanel.syncApiConfigToAgents();
        }
    }

    private void onAnalysisStateChanged(boolean analyzing) {
        activeAnalysisRunning = analyzing;
        if (analyzeButton != null) {
            analyzeButton.setEnabled(!analyzing);
            analyzeButton.setText(analyzing ? "分析中..." : "开始分析");
        }
        if (stopButton != null) {
            stopButton.setEnabled(analyzing);
        }
        if (!analyzing) {
            // 主动分析结束后，把当前选中行的被动流式内容补回面板
            Integer id = getSelectedPassiveScanId();
            if (id != null && passiveScanResultPane != null && pscanStreamBuffers.containsKey(id)) {
                pscanRenderedLen.remove(id);
                pscanSnapshotDone.remove(id);
                passiveScanResultPane.setText("");
                renderPscanStream(id);
            }
        }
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

    private void updateRequestDisplay(RequestData requestData) {
        if (requestData == null) {
            clearHttpEditors();
            return;
        }

        String requestText = requestData.getRequest() != null ? requestData.getRequest() : "";
        if (requestText.isEmpty()) {
            requestEditor.setRequest(HttpRequest.httpRequest());
        } else {
            requestEditor.setRequest(HttpRequest.httpRequest(requestText));
        }

        String responseText = requestData.getResponse();
        if (responseText != null && !responseText.trim().isEmpty()) {
            responseEditor.setResponse(HttpResponse.httpResponse(responseText));
        } else {
            responseEditor.setResponse(HttpResponse.httpResponse());
        }
    }

    private void refreshRequestTable() {
        for (RequestData requestData : requestList) {
            boolean exists = false;
            for (int i = 0; i < passiveScanTableModel.getRowCount(); i++) {
                Integer id = (Integer) passiveScanTableModel.getValueAt(i, 0);
                if (id != null && id == requestData.getId()) {
                    exists = true;
                    break;
                }
            }

            if (!exists) {
                Object[] row = {
                    requestData.getId(),
                    requestData.getMethod(),
                    requestData.getUrl().length() > 60 ? requestData.getUrl().substring(0, 60) + "..." : requestData.getUrl(),
                    requestData.getTimestamp().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")),
                    requestData.hasResponse() ? "是" : "否",
                    "待分析",
                    "手动添加"
                };
                passiveScanTableModel.addRow(row);
            }
        }
    }

    private void performAnalysis() {
        com.ai.analyzer.ui.active.ActiveSessionWorkspace ws = activeSessionWorkspace;
        ActiveAnalysisPanel panel = ws == null ? null : ws.selectedPanel();
        if (panel != null) {
            // 分析输出渲染在主动面板的会话时间线里；被动模式下点「开始分析」
            // 必须先切到主动卡片，否则输出落在隐藏面板（几分钟零反馈）。
            if (analysisModeComboBox != null
                    && MODE_PASSIVE.equals(analysisModeComboBox.getSelectedItem())) {
                analysisModeComboBox.setSelectedItem(MODE_ACTIVE);
            }
            panel.performAnalysis();
        }
    }

    private void stopAnalysis() {
        if (activeSessionWorkspace != null) {
            activeSessionWorkspace.stopSelected();
        }
    }

    private void clearResults() {
        if (activeSessionWorkspace != null) {
            activeSessionWorkspace.clearSelected();
        }
    }

    private void deleteSelectedRequest() {
        deleteSelectedPassiveScanResult();
    }

    private void clearAllRequests() {
        int result = JOptionPane.showConfirmDialog(this, "确定要清空所有请求吗？", "确认", JOptionPane.YES_NO_OPTION);
        if (result == JOptionPane.YES_OPTION) {
            clearPassiveScanResults();
        }
    }

    private void switchToPassiveModeForExternalRequest() {
        // 注意不要像原来那样「已在被动模式就直接返回」：那会跳过 setActiveMode 接线，
        // 而 setSelectedItem 对已选中的项不会再触发 action，targetPane 就一直是 null。
        if (analysisModeComboBox != null
                && !MODE_PASSIVE.equals(analysisModeComboBox.getSelectedItem())) {
            // 触发 combo 的 action 事件会走 switchAnalysisMode，保持 UI 与内部状态一致
            analysisModeComboBox.setSelectedItem(MODE_PASSIVE);
        } else {
            switchAnalysisMode(MODE_PASSIVE);
        }
    }

    public void addRequestFromHttpRequestResponse(String method, String url, HttpRequestResponse requestResponse) {
        try {
            if (passiveScanManager != null) {
                // 右键「发送到AI分析」的目标是**被动扫描**列表。若当前停在主动模式，
                // 请求会被加到看不见的被动卡片里，用户会误以为发到了主动模式。
                // 这里统一切回被动模式再加入并选中新行。
                switchToPassiveModeForExternalRequest();
                ScanResult scanResult = passiveScanManager.addRequest(requestResponse);
                if (scanResult != null) {
                    Object[] rowData = {
                        scanResult.getId(),
                        scanResult.getMethod(),
                        scanResult.getShortUrl(),
                        scanResult.getFormattedTimestamp(),
                        scanResult.hasResponse() ? "是" : "否",
                        "分析中...",
                        "手动添加"
                    };
                    passiveScanTableModel.addRow(rowData);
                    // 立即异步分析，不阻塞用户操作，结果通过 onResultUpdated/onStreamingChunk 回填
                    // 注意传已加入的结果：analyzeSingleRequest 内部会二次 addRequest 命中去重而返回 null
                    passiveScanManager.analyzeAddedRequest(scanResult);
                    // 主动选中新行：否则流式输出找不到「当前选中行」，用户看不到任何输出
                    selectPassiveScanRow(scanResult.getId());
                    api.logging().logToOutput("请求已发送到AI异步分析: " + method + " " + url);
                } else {
                    api.logging().logToOutput("请求已存在，跳过添加: " + method + " " + url);
                }
            }
        } catch (Exception e) {
            api.logging().logToError("添加请求到AI分析器失败: " + e.getMessage());
        }
    }

    public Component getUiComponent() {
        return this;
    }

    public String getApiUrl() {
        return settingsPanel.getApiUrl();
    }

    public String getApiKey() {
        return settingsPanel.getApiKey();
    }

    public String getModel() {
        return settingsPanel.getModel();
    }

    public boolean isEnableSearch() {
        return settingsPanel.isSearchEnabled();
    }

    public String getWorkplaceDirectoryPath() {
        return settingsPanel.getWorkplaceDirectoryPath();
    }

    public boolean isEnableSkills() {
        return settingsPanel.isSkillsEnabled();
    }

    public String getSkillsDirectoryPath() {
        return settingsPanel.getSkillsDirectoryPath();
    }

    /** 侧栏（Burp 编辑器侧边面板）使用的 agent */
    public AgentApiClient getApiClient() {
        return sidebarApiClient;
    }

    /** 请求分析页主动扫描使用的 agent（当前选中的会话；无会话时回落到配置载体客户端） */
    public AgentApiClient getActiveApiClient() {
        AgentApiClient selected = activeSessionWorkspace == null
                ? null : activeSessionWorkspace.selectedClient();
        return selected != null ? selected : apiClient;
    }

    public AgentApiClient getSidebarApiClient() {
        return sidebarApiClient;
    }

    /** 插件卸载时释放主动审计管理器（否则其队列/监听一直挂在 Scanner 上）。 */
    public void disposeForUnload() {
        // 先停所有在途分析，再释放运行时；最后关闭项目（落盘、释放 SQLite 句柄）
        try { stopAnalysis(); } catch (Exception ignored) { }
        if (activeSessionWorkspace != null) {
            try { activeSessionWorkspace.disposeAllForUnload(); } catch (Exception ignored) { }
        }
        if (passiveScanManager != null) {
            try { passiveScanManager.stopPassiveScan(); } catch (Exception ignored) { }
        }
        if (projectBar != null) projectBar.dispose();
        if (projectManagePanel != null) projectManagePanel.dispose();
        if (graphViewerPanel != null) graphViewerPanel.dispose();
        // 解绑会触发各 ChatPanel 的切换前钩子，把防抖中尚未落盘的聊天写回原项目
        for (AgentApiClient c : new AgentApiClient[]{sidebarApiClient, apiClient, organizerClient}) {
            try { c.bindProject(null); } catch (Exception ignored) { }
        }
        if (activeAuditManager != null) {
            try {
                activeAuditManager.dispose();
            } catch (Exception ignored) {
            }
        }
        if (apiClient != null) {
            try { apiClient.shutdownForUnload(); } catch (Exception ignored) { }
        }
        if (sidebarApiClient != null) {
            try { sidebarApiClient.shutdownForUnload(); } catch (Exception ignored) { }
        }
        if (organizerClient != null) {
            try { organizerClient.shutdownForUnload(); } catch (Exception ignored) { }
        }
        projectOps.shutdownNow();
        try { projectManager.close(); } catch (Exception ignored) { }
    }

    private void clearHttpEditors() {
        requestEditor.setRequest(HttpRequest.httpRequest());
        responseEditor.setResponse(HttpResponse.httpResponse());
    }
}
