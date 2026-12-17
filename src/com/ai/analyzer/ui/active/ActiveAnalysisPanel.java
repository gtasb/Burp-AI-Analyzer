package com.ai.analyzer.ui.active;

import burp.api.montoya.MontoyaApi;
import burp.api.montoya.http.message.HttpRequestResponse;

import com.ai.analyzer.core.AgentApiClient;
import com.ai.analyzer.core.RequestData;
import com.ai.analyzer.scan.pscan.ScanResult;
import com.ai.analyzer.ui.UIStyles;
import com.ai.analyzer.util.HttpFormatter;
import com.ai.analyzer.util.TokenUsageTracker;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.text.JTextComponent;
import java.awt.*;

/**
 * 主动分析面板（会话式 UI）。
 *
 * <p>信息结构参考 Claude Code / Codex：
 * <ul>
 *   <li>顶部状态栏：目标、阶段、轮次、Loop 模式、模式、历史</li>
 *   <li>中部会话流：用户消息 / 主动分析 / 整理 agent / 工具调用 / 报告，按消息块排列</li>
 *   <li>底部输入区：Enter 发送，Shift+Enter 换行</li>
 * </ul>
 */
public class ActiveAnalysisPanel extends JPanel {

    private final MontoyaApi api;

    // ========== 依赖注入 ==========
    private AgentApiClient apiClient;
    private Runnable apiClientConfigUpdater;
    private AnalysisStateListener stateListener;
    private PassiveDataSource dataSource;

    // ========== 渲染 / 交互 ==========
    private boolean activeModeSelected = true;
    private volatile HttpRequestResponse pendingDirectRequest;
    private JTextArea promptArea;
    private JTextArea activeModePromptArea;
    /** 被动模式输入框（用户在被动视图里输入提示词的地方） */
    private JTextArea passivePromptArea;

    private final ChatTimeline timeline = new ChatTimeline();
    private ChatTimeline.AssistantBlock currentAssistant;

    private JComboBox<String> planModeComboBox;
    private JComboBox<com.ai.analyzer.core.SessionStore.Session> sessionCombo;
    private JCheckBox autoContinueCheckBox;
    private JPanel statusBar;
    private JLabel targetLabel;
    private JLabel targetDetailLabel;
    private JLabel phaseLabel;
    private JLabel roundLabel;
    private JLabel loopPolicyLabel;
    private JLabel tokenLabel;
    private boolean updatingSessionCombo;
    /** 当前会话 id（= AgentApiClient 的 sessionId；null = 尚未开过会话） */
    private volatile String currentSessionId;

    private java.util.function.BooleanSupplier autoContinueGetter;
    private java.util.function.Consumer<Boolean> autoContinueSetter;
    /** 整理/主动全链路停止：由 AIAnalyzerTab 注入（级联 organizerCoordinator.stop +
     *  organizerClient.cancelStreaming + 本面板 stopAnalysis）。主动模式的停止入口。 */
    private volatile Runnable stopLoopAction;

    // ========== 分析状态 ==========
    private boolean isAnalyzing = false;
    private SwingWorker<Void, String> currentWorker;
    private volatile int analysisRunId = 0;
    private int activeRound = 0;
    private volatile java.util.function.Consumer<AgentApiClient.CompletedRun> onRunCompleted;
    private volatile Runnable onRunStarted;

    /** 上一轮上下文，供 Loop 模式复用同一请求 */
    private volatile String lastHttpContent = "";
    private volatile String lastTargetDesc = "";
    private volatile String lastDetail = "";
    private volatile String lastMethod = null;
    private volatile String lastUrl = null;
    private volatile boolean lastHasRequest = false;
    /** 本轮是否由整理 agent 的 Loop 模式触发（true 时不重复注入侧栏摘要） */
    private boolean nextRunAuto;
    /** clear/新会话递增：挂起的 organizer 异步回调据此丢弃过期追加 */
    private volatile int clearGeneration;

    /** 主动分析的思考增量（节流后显示在消息块里） */
    private final StringBuilder currentThinking = new StringBuilder();
    private static final int MAX_THINKING_CHARS = 8_000;
    private static final long THINKING_RENDER_MS = 200;
    private long lastThinkingRenderAt;
    private int attemptThinkingLen;

    private final java.util.function.Consumer<String> modelBehaviorConsumer =
            behavior -> {
                // ATTEMPT_START / RETRYING 是回滚检查点协议：必须同步在 EDT 上完成，
                // 保证检查点/回滚发生在下一批流式 chunk 到达之前。
                if (behavior != null && (behavior.startsWith("ATTEMPT_START")
                        || behavior.startsWith("RETRYING"))) {
                    if (SwingUtilities.isEventDispatchThread()) {
                        handleModelBehavior(behavior);
                    } else {
                        try {
                            SwingUtilities.invokeAndWait(() -> handleModelBehavior(behavior));
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } catch (java.lang.reflect.InvocationTargetException ignored) {
                        }
                    }
                } else {
                    SwingUtilities.invokeLater(() -> handleModelBehavior(behavior));
                }
            };

    public ActiveAnalysisPanel(MontoyaApi api) {
        this.api = api;
        buildUi();
        refreshSessionCombo();
    }

    public void bind(AgentApiClient client, Runnable configUpdater,
                     AnalysisStateListener listener, PassiveDataSource ds) {
        this.apiClient = client;
        this.apiClientConfigUpdater = configUpdater;
        this.stateListener = listener;
        this.dataSource = ds;
        setupAgentHITL();
        // 启动即回到该项目上次的主动会话（客户端已从项目状态恢复 sessionId）
        restoreSessionFromClient();
    }

    public void setActiveMode(boolean active, JTextArea prompt) {
        this.activeModeSelected = active;
        // 主动模式固定绑回自己的输入区；否则从 passive 切回来后 promptArea 还指着
        // 被动输入框，performAnalysis 读到空文本、把用户输入换成默认提示词
        if (prompt != null && !active) {
            this.passivePromptArea = prompt;
            this.promptArea = prompt;
        } else if (active) {
            this.promptArea = activeModePromptArea;
        }
    }

    public JTextArea getPromptArea() {
        return activeModePromptArea;
    }

    /** 本面板绑定的 ACTIVE 客户端（多会话工作区/清理缓存等外部入口使用）。 */
    public AgentApiClient getApiClient() {
        return apiClient;
    }

    /** 面板标题用：当前会话 id（未开过会话时 null）。 */
    public String getCurrentSessionId() {
        return currentSessionId;
    }

    /** workplace 变更后刷新会话列表（外部入口，保留旧方法名语义）。 */
    public void reloadRunHistory() {
        refreshSessionCombo();
    }

    /** 当前项目的会话存储；未绑定项目时为 null。 */
    private com.ai.analyzer.core.SessionStore sessionStore() {
        com.ai.analyzer.project.ProjectContext ctx = apiClient == null ? null : apiClient.project();
        return ctx == null ? null : ctx.sessions();
    }

    /**
     * 切换项目后重置面板（EDT）：中断在途分析，丢弃旧项目的一切 UI 状态与迟到回调，
     * 恢复新项目上次的主动会话并重放其轮次（没有则空白），刷新会话下拉。
     */
    public void resetForProject() {
        // 整理链可能仍在跑：走完整的停止路径（停 coordinator + 整理 agent），不能只把按钮藏起来
        stopOrganizerIfRunning();
        clearGeneration++;
        analysisRunId++;
        if (currentWorker != null && !currentWorker.isDone()) {
            if (apiClient != null) {
                apiClient.cancelStreaming();
            }
            currentWorker.cancel(true);
        }
        if (apiClient != null) {
            apiClient.removeModelBehaviorConsumer(modelBehaviorConsumer);
        }
        currentWorker = null;
        isAnalyzing = false;
        if (currentAssistant != null) {
            currentAssistant.finish();
            currentAssistant = null;
        }
        pendingDirectRequest = null;
        lastHttpContent = "";
        lastTargetDesc = "";
        lastDetail = "";
        lastMethod = null;
        lastUrl = null;
        lastHasRequest = false;
        nextRunAuto = false;
        currentThinking.setLength(0);
        lastThinkingRenderAt = 0;
        activeRound = 0;
        currentSessionId = null;
        // 提示词输入框是全局设置（随设置保存/恢复），切项目不清空
        timeline.clear();
        if (targetLabel != null) targetLabel.setText("自由对话");
        if (targetDetailLabel != null) targetDetailLabel.setText("");
        if (phaseLabel != null) phaseLabel.setText("阶段：空闲");
        if (roundLabel != null) roundLabel.setText("轮次：0");
        restoreSessionFromClient();
        notifyStateChanged();
    }

    /**
     * 客户端的会话 id 被外部改变后（如设置页「清理 AGENT_MEMORY」调用 purgeAgentMemory）重新对齐（EDT）：
     * 停分析与整理链、清时间线，按客户端当前 id 恢复（无记录则空白），刷新下拉。
     */
    public void syncSessionFromClient() {
        if (apiClient == null) return;
        if (isAnalyzing) {
            stopAnalysis();
        }
        stopOrganizerIfRunning();
        clearGeneration++;
        analysisRunId++;
        currentSessionId = null;
        currentThinking.setLength(0);
        activeRound = 0;
        setLoopRound(0);
        timeline.clear();
        setOrganizerPhase("空闲");
        restoreSessionFromClient();
        notifyStateChanged();
    }

    /** 以客户端当前 sessionId 为准恢复会话：有记录则重放，没有则空白。 */
    private void restoreSessionFromClient() {
        if (apiClient == null) {
            refreshSessionCombo();
            return;
        }
        String sid = apiClient.getCurrentSessionId();
        com.ai.analyzer.core.SessionStore store = sessionStore();
        com.ai.analyzer.core.SessionStore.SessionDetail detail =
                store == null || sid == null ? null : store.detail(sid);
        if (detail != null) {
            currentSessionId = sid;
            timeline.clear();
            replayTurns(detail);
            setOrganizerPhase("会话 · " + detail.session().title());
        }
        refreshSessionCombo();
    }

    private void replayTurns(com.ai.analyzer.core.SessionStore.SessionDetail detail) {
        if (detail.turns().isEmpty()) {
            timeline.addSystem("会话「" + detail.session().title() + "」还没有记录的轮次");
            activeRound = 0;
            setLoopRound(0);
            return;
        }
        timeline.addSystem("已恢复会话「" + detail.session().title() + "」（可继续对话）");
        for (com.ai.analyzer.core.SessionStore.Turn t : detail.turns()) {
            timeline.replayRun(t.time() > 0
                    ? java.time.LocalDateTime.ofInstant(
                            java.time.Instant.ofEpochMilli(t.time()),
                            java.time.ZoneId.systemDefault()).format(
                            java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm"))
                    : "", t.method(), t.url(), t.prompt(), t.result());
        }
        activeRound = detail.turns().size();
        setLoopRound(activeRound);
    }

    /** 整理 agent 正在跑时先停掉整条链（切换/新建/删除会话前调用）。 */
    private void stopOrganizerIfRunning() {
        if (!organizerRunning) return;
        Runnable action = stopLoopAction;
        if (action != null) {
            action.run();
        }
        organizerRunning = false;
        updateStopButtonState();
    }

    public boolean isAnalyzing() {
        return isAnalyzing;
    }

    public void setOnRunCompleted(java.util.function.Consumer<AgentApiClient.CompletedRun> callback) {
        this.onRunCompleted = callback;
    }

    public void setOnRunStarted(Runnable callback) {
        this.onRunStarted = callback;
    }

    public boolean continueWithInstruction(String instruction) {
        RoundTag tag = lastOrganizerTag;
        if (tag != null && !tagIsCurrent(tag)) {
            // 旧项目/旧会话的整理结论迟到：静默丢弃（返回 true，避免调用方据此 stop 掉当前的循环）
            com.ai.analyzer.util.AppLogBuffer.info("ActiveAnalysisPanel",
                    "丢弃迟到的整理续跑（界面代数不一致：clearGen=" + tag.clearGen() + "/" + clearGeneration
                            + " epoch=" + tag.epoch() + "/" + (apiClient != null ? apiClient.projectEpoch() : -1) + "）");
            lastOrganizerTag = null;
            return true;
        }
        if (isAnalyzing || apiClient == null) {
            com.ai.analyzer.util.AppLogBuffer.info("ActiveAnalysisPanel",
                    "整理续跑未启动：isAnalyzing=" + isAnalyzing + " apiClient=" + (apiClient != null));
            return false;
        }
        String prompt = instruction == null ? "" : instruction.trim();
        if (prompt.isEmpty()) {
            com.ai.analyzer.util.AppLogBuffer.info("ActiveAnalysisPanel", "整理续跑未启动：指令为空");
            return false;
        }
        com.ai.analyzer.util.AppLogBuffer.info("ActiveAnalysisPanel",
                "Loop 续跑启动（" + (lastHttpContent.isEmpty() ? "自由对话轮" : "带报文轮")
                        + "），指令前 120 字: "
                        + (prompt.length() > 120 ? prompt.substring(0, 120) + "…" : prompt));
        // Loop 模式自由对话轮（无绑定请求）：直接以指令作为下一轮的用户输入继续。
        // 旧行为是「填回输入框后停止」，会让 Loop 链在自由对话轮上断掉
        // （organizer 明明给了继续指令，面板却显示"已停止：主动分析未启动"）。
        if (lastHttpContent.isEmpty()) {
            nextRunAuto = true;
            try {
                startAnalysisWorker("", prompt, "自由对话模式", "Loop 模式继续（整理 agent 指令）",
                        null, null, false);
            } finally {
                nextRunAuto = false;
            }
            return true;
        }
        nextRunAuto = true;
        try {
            startAnalysisWorker(lastHttpContent, prompt, lastTargetDesc, lastDetail,
                    lastMethod, lastUrl, lastHasRequest);
        } finally {
            nextRunAuto = false;
        }
        return true;
    }

    public boolean getPlanModeSelected() {
        return planModeComboBox != null && planModeComboBox.getSelectedIndex() == 1;
    }

    public void setPlanModeSelected(boolean planMode) {
        if (planModeComboBox != null) {
            planModeComboBox.setSelectedIndex(planMode ? 1 : 0);
        }
    }

    // ================= UI =================

    private void buildUi() {
        setLayout(new BorderLayout(0, 0));
        setBorder(new EmptyBorder(0, 0, 0, 0));

        // 头部单行：目标 + 目标详情 + Loop 模式 + 计划模式 | 阶段/轮次/token + 停止（用户反馈：合并成一行）
        add(buildHeader(), BorderLayout.NORTH);

        add(timeline, BorderLayout.CENTER);

        add(buildComposer(), BorderLayout.SOUTH);
    }

    /** 单行头部：目标/目标详情/Loop 模式/计划模式 + 阶段/轮次/token + 停止。 */
    private JPanel buildHeader() {
        JPanel bar = new JPanel(new BorderLayout(6, 0));
        bar.setOpaque(false);
        bar.setBorder(new EmptyBorder(2, 4, 2, 4));

        JPanel row = new JPanel();
        row.setLayout(new BoxLayout(row, BoxLayout.X_AXIS));
        row.setOpaque(false);

        targetLabel = new JLabel("自由对话");
        UIStyles.setFont(targetLabel, 12f, Font.BOLD);
        targetLabel.setForeground(new Color(0x2a7de1));
        targetLabel.setAlignmentY(Component.CENTER_ALIGNMENT);
        row.add(targetLabel);
        row.add(Box.createHorizontalStrut(8));

        targetDetailLabel = new JLabel("");
        UIStyles.setFont(targetDetailLabel, 11f, Font.PLAIN);
        targetDetailLabel.setForeground(UIStyles.hintColor());
        targetDetailLabel.setAlignmentY(Component.CENTER_ALIGNMENT);
        row.add(targetDetailLabel);
        row.add(Box.createHorizontalStrut(10));

        autoContinueCheckBox = new JCheckBox("Loop 模式", true);
        autoContinueCheckBox.setToolTipText("每轮结束后由整理 agent 判断是否继续；关闭后只整理入图并出报告");
        autoContinueCheckBox.setFocusable(false);
        autoContinueCheckBox.setAlignmentY(Component.CENTER_ALIGNMENT);
        UIStyles.setFont(autoContinueCheckBox, 11f, Font.PLAIN);
        autoContinueCheckBox.addActionListener(e -> {
            if (autoContinueSetter != null) autoContinueSetter.accept(autoContinueCheckBox.isSelected());
            updateLoopPolicyLabel();
        });
        row.add(autoContinueCheckBox);
        row.add(Box.createHorizontalStrut(6));

        planModeComboBox = new JComboBox<>(new String[]{"普通", "计划"});
        planModeComboBox.setToolTipText("计划模式：Agent 先只读调查并写计划，提交 plan_exit 时请求批准");
        planModeComboBox.setMaximumSize(new Dimension(64, 24));
        planModeComboBox.setPreferredSize(new Dimension(64, 24));
        planModeComboBox.setAlignmentY(Component.CENTER_ALIGNMENT);
        planModeComboBox.addActionListener(e -> handlePlanModeChanged());
        row.add(planModeComboBox);
        row.add(Box.createHorizontalStrut(12));

        // 会话切换已移到左侧会话栏（ActiveSessionWorkspace）：本面板不再显示会话下拉、新会话、
        // 删除按钮。sessionCombo 仍保留为不可见的数据模型（既有会话恢复逻辑与测试使用）。
        sessionCombo = new JComboBox<>();
        sessionCombo.setRenderer(new javax.swing.DefaultListCellRenderer() {
            @Override
            public java.awt.Component getListCellRendererComponent(
                    javax.swing.JList<?> list, Object value, int index,
                    boolean isSelected, boolean cellHasFocus) {
                java.awt.Component c = super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
                if (value instanceof com.ai.analyzer.core.SessionStore.Session s) {
                    // 下拉条目换行显示：标题一行，时间+轮次一行
                    setToolTipText(s.title() + "\n" + s.createdTime() + " · " + s.turnCount() + " 轮");
                }
                return c;
            }
        });
        sessionCombo.addActionListener(e -> {
            if (updatingSessionCombo) return;
            if (isAnalyzing) {
                // 运行中拒绝切换并弹回当前选择
                refreshSessionCombo();
                timeline.addSystem("分析进行中，暂不能切换会话");
                return;
            }
            Object selected = sessionCombo.getSelectedItem();
            if (selected instanceof com.ai.analyzer.core.SessionStore.Session s) {
                switchToSession(s);
            }
        });

        phaseLabel = new JLabel("阶段：空闲");
        UIStyles.setFont(phaseLabel, 11f, Font.PLAIN);
        phaseLabel.setForeground(UIStyles.hintColor());
        phaseLabel.setAlignmentY(Component.CENTER_ALIGNMENT);
        row.add(phaseLabel);
        row.add(Box.createHorizontalStrut(8));

        roundLabel = new JLabel("轮次：0");
        UIStyles.setFont(roundLabel, 11f, Font.PLAIN);
        roundLabel.setForeground(UIStyles.hintColor());
        roundLabel.setAlignmentY(Component.CENTER_ALIGNMENT);
        row.add(roundLabel);
        row.add(Box.createHorizontalStrut(8));

        tokenLabel = new JLabel(TokenUsageTracker.instance().snapshot().summary());
        UIStyles.setFont(tokenLabel, 10f, Font.PLAIN);
        tokenLabel.setForeground(UIStyles.hintColor());
        tokenLabel.setAlignmentY(Component.CENTER_ALIGNMENT);
        row.add(tokenLabel);
        // USAGE 事件到达时即时刷新（此前只在 setOrganizerPhase/buildUi 时读一次快照，
        // 分析运行中永远显示 0；被动状态栏有自己的 listener，这里给主动面板接同一份）
        TokenUsageTracker.instance().setListener(snapshot ->
                SwingUtilities.invokeLater(() -> {
                    if (tokenLabel != null) tokenLabel.setText(snapshot.summary());
                }));

        row.add(Box.createHorizontalGlue());
        bar.add(row, BorderLayout.CENTER);

        // 停止按钮：分析中/整理中始终可见可点，级联停掉主动 agent + 整理 agent + 排队的下一轮。
        stopLoopButton = new JButton("停止");
        stopLoopButton.setToolTipText("停止当前主动分析 / 整理 agent / Loop 循环");
        UIStyles.styleSecondary(stopLoopButton);
        stopLoopButton.setMargin(new Insets(1, 8, 1, 8));
        stopLoopButton.setFocusable(false);
        stopLoopButton.setVisible(false);
        stopLoopButton.addActionListener(e -> {
            Runnable action = stopLoopAction;
            if (action != null) {
                action.run();
            } else {
                stopAnalysis();
            }
        });
        bar.add(stopLoopButton, BorderLayout.EAST);
        statusBar = bar;
        return bar;
    }

    /** 输入框自适应行数范围 */
    private static final int COMPOSER_MIN_ROWS = 2;
    private static final int COMPOSER_MAX_ROWS = 18;
    /** 用户手动拖高后的固定行数（-1 = 未手动设置，自适应模式） */
    private int composerManualRows = -1;
    private JScrollPane promptScroll;
    private JTextArea promptGripTarget;

    private JPanel buildComposer() {
        JPanel panel = new JPanel(new BorderLayout(4, 2));
        panel.setBorder(UIStyles.scrollBorder());

        activeModePromptArea = new JTextArea(COMPOSER_MIN_ROWS, 60);
        activeModePromptArea.setLineWrap(true);
        activeModePromptArea.setWrapStyleWord(true);
        UIStyles.setFont(activeModePromptArea, 13f, Font.PLAIN);
        applyEditorTheme(activeModePromptArea);
        activeModePromptArea.addKeyListener(new java.awt.event.KeyAdapter() {
            @Override
            public void keyPressed(java.awt.event.KeyEvent e) {
                if (e.getKeyCode() == java.awt.event.KeyEvent.VK_ENTER && !e.isShiftDown()) {
                    e.consume();
                    sendFromComposer();
                }
            }
        });
        // 内容变化时自适应行数（用户未手动拖高时）：
        // 行数随实际内容行数增长，回满 2 行；封顶 18 行后内滚动
        activeModePromptArea.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            @Override public void insertUpdate(javax.swing.event.DocumentEvent e) { adaptComposerRows(); }
            @Override public void removeUpdate(javax.swing.event.DocumentEvent e) { adaptComposerRows(); }
            @Override public void changedUpdate(javax.swing.event.DocumentEvent e) { adaptComposerRows(); }
        });
        promptArea = activeModePromptArea;
        promptGripTarget = activeModePromptArea;
        promptScroll = new JScrollPane(activeModePromptArea);
        promptScroll.setVerticalScrollBarPolicy(JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED);
        promptScroll.setHorizontalScrollBarPolicy(JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        panel.add(promptScroll, BorderLayout.CENTER);

        // 顶部拖拽条：上下拖调节输入框行数（拖过即进入手动模式，不再自适应；
        // 拖回 ≤2 行恢复自适应）。光标给北向缩放提示。
        JPanel grip = new JPanel() {
            @Override
            protected void paintComponent(java.awt.Graphics g) {
                super.paintComponent(g);
                java.awt.Graphics2D g2 = (java.awt.Graphics2D) g.create();
                try {
                    g2.setRenderingHint(java.awt.RenderingHints.KEY_ANTIALIASING,
                            java.awt.RenderingHints.VALUE_ANTIALIAS_ON);
                    int w = getWidth();
                    g2.setColor(new Color(0x9a, 0xa3, 0xb0));
                    g2.fillRoundRect(w / 2 - 24, 4, 48, 4, 3, 3);
                } finally {
                    g2.dispose();
                }
            }
        };
        grip.setPreferredSize(new Dimension(8, 10));
        grip.setCursor(Cursor.getPredefinedCursor(Cursor.N_RESIZE_CURSOR));
        grip.setToolTipText("拖动调节输入框高度（拖回最小恢复自适应）");
        grip.addMouseListener(new java.awt.event.MouseAdapter() {
            int dragYStart = 0;
            int rowsStart = 0;

            @Override
            public void mousePressed(java.awt.event.MouseEvent e) {
                dragYStart = e.getYOnScreen();
                rowsStart = activeModePromptArea.getRows();
            }

            @Override
            public void mouseDragged(java.awt.event.MouseEvent e) {
                int dy = e.getYOnScreen() - dragYStart;
                // 一行约 20px（13f YaHei）
                int newRows = rowsStart - dy / 20;
                newRows = Math.max(COMPOSER_MIN_ROWS, Math.min(COMPOSER_MAX_ROWS, newRows));
                if (newRows != activeModePromptArea.getRows()) {
                    activeModePromptArea.setRows(newRows);
                    // 拖过 = 手动模式（除非拖回最小值）
                    composerManualRows = newRows > COMPOSER_MIN_ROWS ? newRows : -1;
                    panel.revalidate();
                    panel.repaint();
                }
            }
        });
        panel.add(grip, BorderLayout.NORTH);

        // 无独立「插话」按钮（用户决定）：运行中 Enter 即插话（见 sendFromComposer），
        // 提示语放进输入框 tooltip
        activeModePromptArea.setToolTipText("Enter 发送 / 运行中 Enter 插话（不打断当前分析）· Shift+Enter 换行 · 顶部拖条可调高度");
        return panel;
    }

    /** 自适应行数：跟随实际内容行数（手动拖高后禁用，直到拖回最小）。 */
    private void adaptComposerRows() {
        if (composerManualRows > 0 || activeModePromptArea == null) return;
        JTextArea area = activeModePromptArea;
        int contentRows = area.getLineCount();
        // 换行后的软行也按字符量估算（长段落一行 >60 字符时）：
        // 用文档长度 / 每行字符数上界，取与显式行数的较大者
        int est = Math.max(contentRows, area.getDocument().getLength() / 58 + 1);
        int target = Math.max(COMPOSER_MIN_ROWS, Math.min(COMPOSER_MAX_ROWS, est));
        if (target != area.getRows()) {
            final int t = target;
            SwingUtilities.invokeLater(() -> {
                area.setRows(t);
                if (promptScroll != null) {
                    promptScroll.revalidate();
                    promptScroll.repaint();
                }
            });
        }
    }

    /**
     * 输入框发送：空闲时开始分析，运行中则把内容作为插话注入当前 agent。
     */
    private void sendFromComposer() {
        String text = activeModePromptArea == null ? "" : activeModePromptArea.getText().trim();
        if (isAnalyzing) {
            if (text.isEmpty()) return;
            if (apiClient != null && apiClient.interject(text)) {
                timeline.addInterjection(text, "运行中插话");
                activeModePromptArea.setText("");
                resetComposerHeight();
            } else {
                timeline.addSystem("插话失败：当前没有可插入的运行实例");
            }
            return;
        }
        performAnalysis();
    }

    /** 发送后收缩回最小行数（自适应模式下；手动模式保持用户设置）。 */
    private void resetComposerHeight() {
        if (composerManualRows > 0 || activeModePromptArea == null) return;
        activeModePromptArea.setRows(COMPOSER_MIN_ROWS);
        if (promptScroll != null) {
            promptScroll.revalidate();
        }
    }

    private void applyEditorTheme(JTextComponent component) {
        component.setBackground(UIManager.getColor("TextArea.background"));
        component.setForeground(UIManager.getColor("TextArea.foreground"));
        component.setCaretColor(UIManager.getColor("TextArea.caretForeground"));
    }

    private void handlePlanModeChanged() {
        if (planModeComboBox == null || apiClient == null) return;
        boolean planMode = planModeComboBox.getSelectedIndex() == 1;
        apiClient.setEnablePlanMode(planMode);
        api.logging().logToOutput(planMode
                ? "已切换到计划模式：Agent 将先写计划并在执行前请求批准"
                : "已切换到普通模式：Agent 直接执行");
    }

    private void setupAgentHITL() {
        apiClient.setRequireConfirmHandler((toolName, summary) -> true);
    }

    // ================= 分析入口 =================

    public void performAnalysis() {
        if (isAnalyzing || apiClient == null) return;

        if (apiClient.isAnalysisInFlight()) {
            timeline.addSystem(AgentApiClient.CONCURRENT_ANALYSIS_MESSAGE);
            return;
        }

        Runnable started = onRunStarted;
        if (started != null) started.run();

        HttpRequestResponse direct = pendingDirectRequest;
        pendingDirectRequest = null;
        if (direct != null) {
            String prompt = promptSourceText();
            String httpContent = HttpFormatter.formatHttpRequestResponse(direct);
            String method = direct.request() != null ? direct.request().method() : "";
            String url = "";
            try {
                try { url = direct.request().url(); } catch (Exception ignored) {}
            } catch (Exception ignored) {}
            String targetDesc = method + " " + (url.length() > 100 ? url.substring(0, 100) + "..." : url);
            String detail = "报文 " + httpContent.length() + " 字节";
            updateTargetInfo(targetDesc, detail);
            if (isEmpty(prompt)) prompt = "请分析这个请求中可能存在的安全漏洞，并给出渗透测试建议";
            if (apiClientConfigUpdater != null) apiClientConfigUpdater.run();
            startAnalysisWorker(httpContent, prompt, targetDesc, detail, method, url, true);
            return;
        }

        Object selection = null;
        int viewRow = (!activeModeSelected && dataSource != null) ? dataSource.getSelectedViewRow() : -1;
        if (viewRow >= 0) {
            selection = dataSource.selectionForViewRow(viewRow);
        }
        RequestData requestData = selection instanceof RequestData rd ? rd : null;
        ScanResult scanResult = selection instanceof ScanResult sr ? sr : null;

        String userPrompt = promptSourceText();
        if (userPrompt.isEmpty()) {
            userPrompt = (requestData != null || scanResult != null)
                    ? "请分析这个请求中可能存在的安全漏洞，并给出渗透测试建议" : "";
        }

        String httpContent = "";
        if (scanResult != null && scanResult.getRequestResponse() != null) {
            httpContent = HttpFormatter.formatHttpRequestResponse(scanResult.getRequestResponse());
        } else if (requestData != null) {
            httpContent = requestData.getFullRequestResponse();
        }

        String targetDesc;
        String detail;
        if (scanResult != null) {
            targetDesc = scanResult.getMethod() + " " + scanResult.getShortUrl();
            detail = "Host: " + scanResult.getHost() + " · 报文 " + httpContent.length() + " 字节";
        } else if (requestData != null) {
            String url = requestData.getUrl();
            targetDesc = requestData.getMethod() + " " + (url.length() > 100 ? url.substring(0, 100) + "..." : url);
            String host = extractHost(url);
            detail = (host.isEmpty() ? "" : "Host: " + host + " · ") + "报文 " + httpContent.length() + " 字节";
        } else {
            targetDesc = "自由对话";
            detail = "";
        }
        updateTargetInfo(targetDesc, detail);
        if (requestData == null && scanResult == null) {
            api.logging().logToOutput("当前没有选择请求，将以自由对话模式进行分析");
        }
        if (apiClientConfigUpdater != null) {
            apiClientConfigUpdater.run();
        }
        String method = scanResult != null ? scanResult.getMethod()
                : requestData != null ? requestData.getMethod() : null;
        String url = scanResult != null ? scanResult.getUrl()
                : requestData != null ? requestData.getUrl() : null;
        boolean hasRequest = method != null && url != null;
        startAnalysisWorker(httpContent, userPrompt, targetDesc, detail, method, url, hasRequest);
    }

    private void startAnalysisWorker(String httpContent, String userPrompt, String targetDesc,
                                     String detail, String method, String url, boolean hasRequest) {
        isAnalyzing = true;
        signaledOrganizerRun = null;
        lastHttpContent = httpContent == null ? "" : httpContent;
        lastTargetDesc = targetDesc == null ? "" : targetDesc;
        lastDetail = detail == null ? "" : detail;
        lastMethod = method;
        lastUrl = url;
        lastHasRequest = hasRequest;
        // 开跑前登记客户端当前的会话 id（不要跑完再换新 id：那会让第二轮丢掉首轮上下文）
        final com.ai.analyzer.project.ProjectContext runProject = apiClient != null ? apiClient.project() : null;
        final String runSessionId;
        if (apiClient != null) {
            apiClient.setNextRunContext(method, url, hasRequest);
            if (nextRunAuto) {
                apiClient.setNextRunIsAutoRound();
            }
            apiClient.clearLastCompletedRun();
            runSessionId = apiClient.ensureTrackedSession(sessionTitle(method, url));
            if (!runSessionId.equals(currentSessionId)) {
                currentSessionId = runSessionId;
                refreshSessionCombo();
            }
        } else {
            runSessionId = currentSessionId;
        }
        final int runId = ++analysisRunId;
        // 本轮的界面代数与项目代数：整理 agent 之后对本轮的投递都要与它对账
        final RoundTag runTag = new RoundTag(clearGeneration, apiClient != null ? apiClient.projectEpoch() : -1);
        activeRound++;
        setLoopRound(activeRound);
        setOrganizerPhase("主动分析中（第 " + activeRound + " 轮）");
        notifyStateChanged();

        if (apiClient != null) {
            apiClient.addModelBehaviorConsumer(modelBehaviorConsumer);
        }
        if (activeModePromptArea != null) {
            activeModePromptArea.setText("");
            resetComposerHeight();
        }

        timeline.addUser(userPrompt == null ? "" : userPrompt, targetDesc);
        if (httpContent != null && httpContent.length() > HttpFormatter.DEFAULT_MAX_LENGTH) {
            timeline.addSystem("HTTP 内容过长（" + httpContent.length() + " 字符），完整报文已缓存，提示词仅含预览与 fileId");
        }
        currentAssistant = timeline.startAssistant("主动分析");
        final ChatTimeline.AssistantBlock block = currentAssistant;
        final long startTime = System.currentTimeMillis();

        currentWorker = new SwingWorker<Void, String>() {
            @Override
            protected Void doInBackground() {
                try {
                    // 带上 EDT 上捕获的项目代数与会话 id：其间切了项目/会话则客户端放弃本轮
                    apiClient.analyzeRequestStream(
                            httpContent == null ? "" : httpContent,
                            userPrompt == null ? "" : userPrompt,
                            chunk -> {
                                if (isCancelled() || !isAnalyzing || runId != analysisRunId) return;
                                block.append(chunk);
                            },
                            runTag.epoch(), runSessionId);
                } catch (Exception e) {
                    if (isCancelled() || runId != analysisRunId) return null;
                    SwingUtilities.invokeLater(() -> timeline.addSystem("分析错误: " + e.getMessage()));
                }
                return null;
            }

            @Override
            protected void done() {
                try {
                    get();
                    if (runId != analysisRunId) return;
                    if (!isCancelled()) {
                        block.finish();
                        timeline.finishAssistant();
                        currentAssistant = null;
                        String result = block.text();
                        recordRunAsync(runProject, runSessionId, method, url, userPrompt, result);
                        java.util.function.Consumer<AgentApiClient.CompletedRun> cb = onRunCompleted;
                        // Loop 模式勾选时，任何分析完成都触发 organizer（含自由对话轮）。
                        // organizer 的系统提示词已约束它不做无关侦察，只整理本轮产出。
                        // 真相源是 autoContinueGetter（设置页框），不要只看本面板框——
                        // 保存设置/applySettings 会改设置页框但不通知本面板框，
                        // 曾经出现「面板看着是开的、实际判定为关」（用户 2026-11-21）。
                        boolean loopEnabled = autoContinueGetter != null
                                ? autoContinueGetter.getAsBoolean()
                                : autoContinueCheckBox != null && autoContinueCheckBox.isSelected();
                        // 面板框与真相源不一致时刷成一致（用户下次看到的就是真实状态）
                        if (autoContinueCheckBox != null
                                && autoContinueCheckBox.isSelected() != loopEnabled) {
                            final boolean le = loopEnabled;
                            SwingUtilities.invokeLater(() -> {
                                autoContinueCheckBox.setSelected(le);
                                updateLoopPolicyLabel();
                            });
                        }
                        // Loop 关闭也要交接：整理 agent 负责把证据入图并出报告，只是不再续跑
                        if (cb != null && apiClient != null) {
                            AgentApiClient.CompletedRun completedRun = apiClient.getLastCompletedRun();
                            if (completedRun != null) {
                                roundTags.put(completedRun, runTag);
                                SwingUtilities.invokeLater(() -> cb.accept(completedRun));
                            } else if (nextRunAuto) {
                                SwingUtilities.invokeLater(() -> timeline.addSystem(
                                        "本轮未产生交接信息，Loop 模式已终止"));
                            }
                        }
                    }
                    updateTargetInfo(targetDesc, buildStatusSuffix(detail, startTime));
                } catch (Exception e) {
                    if (!isCancelled() && runId == analysisRunId) {
                        SwingUtilities.invokeLater(() -> timeline.addSystem("分析错误: " + e.getMessage()));
                    }
                } finally {
                    if (runId == analysisRunId) {
                        if (apiClient != null) {
                            apiClient.removeModelBehaviorConsumer(modelBehaviorConsumer);
                        }
                        isAnalyzing = false;
                        notifyStateChanged();
                    }
                }
            }
        };
        currentWorker.execute();
    }

    private String buildStatusSuffix(String detail, long startTime) {
        long elapsedMs = System.currentTimeMillis() - startTime;
        String elapsed = elapsedMs < 1000 ? elapsedMs + " ms" : String.format("%.1f s", elapsedMs / 1000.0);
        StringBuilder sb = new StringBuilder();
        if (detail != null && !detail.isEmpty()) sb.append(detail).append(" | ");
        sb.append("耗时 ").append(elapsed);
        if (apiClient != null && apiClient.getModel() != null && !apiClient.getModel().isBlank()) {
            sb.append(" · 模型 ").append(apiClient.getModel());
        }
        sb.append(" · ").append(TokenUsageTracker.instance().snapshot().summary());
        return sb.toString();
    }

    private static boolean isEmpty(String s) {
        return s == null || s.isBlank();
    }

    /**
     * 读取用户实际输入的提示词：主动流程（activeModeSelected）读主动输入框，
     * 被动流程（从被动视图点「开始分析」）读被动输入框。两个字段都可能为 null（测试环境）。
     */
    private String promptSourceText() {
        JTextArea src = activeModeSelected ? activeModePromptArea : passivePromptArea;
        if (src == null) src = promptArea;
        return src == null ? "" : src.getText().trim();
    }

    public void analyzeDirectRequest(HttpRequestResponse requestResponse) {
        if (requestResponse == null || requestResponse.request() == null) return;
        this.pendingDirectRequest = requestResponse;
        performAnalysis();
    }

    private static String extractHost(String url) {
        if (url == null || url.isBlank()) return "";
        try {
            java.net.URI uri = java.net.URI.create(url);
            return uri.getHost() != null ? uri.getHost() : "";
        } catch (Exception e) {
            return "";
        }
    }

    // ================= 运行控制 =================

    public void stopAnalysis() {
        if (currentWorker != null && !currentWorker.isDone()) {
            if (apiClient != null) {
                apiClient.cancelStreaming();
                apiClient.removeModelBehaviorConsumer(modelBehaviorConsumer);
            }
            analysisRunId++;
            currentWorker.cancel(true);
            isAnalyzing = false;
            if (currentAssistant != null) {
                currentAssistant.finish();
                timeline.finishAssistant();
                currentAssistant = null;
            }
            timeline.addSystem("[输出已中断]");
            notifyStateChanged();
            resetOrganizerUiState();
            api.logging().logToOutput("用户中断了AI分析");
        } else {
            // worker 已结束但整理 agent 还在跑：单独停整理链
            resetOrganizerUiState();
        }
    }

    public void clearResults() {
        clearGeneration++;
        // 无论 worker 是否已 done，都递增 runId：done() 回调可能还在 EDT 队列里，
        // 不递增的话它仍会执行 block.finish() + recordRunAsync + organizer 追加。
        analysisRunId++;
        if (currentWorker != null && !currentWorker.isDone()) {
            if (apiClient != null) {
                apiClient.cancelStreaming();
                apiClient.removeModelBehaviorConsumer(modelBehaviorConsumer);
            }
            currentWorker.cancel(true);
            isAnalyzing = false;
            notifyStateChanged();
        }
        if (currentAssistant != null) {
            currentAssistant.finish();
            currentAssistant = null;
        }
        timeline.clear();
        resetOrganizerUiState();
        if (apiClient != null) apiClient.clearContext();
    }

    /** 清空/停止后复位整理阶段文案与停止按钮（整理线程可能不再投递终态阶段）。 */
    private void resetOrganizerUiState() {
        signaledOrganizerRun = null;
        lastOrganizerTag = null;
        organizerRunning = false;
        if (phaseLabel != null) phaseLabel.setText("阶段：空闲");
        updateStopButtonState();
    }

    // ================= 状态 / 事件 =================

    private void updateTargetInfo(String targetDesc, String detail) {
        SwingUtilities.invokeLater(() -> {
            if (targetLabel != null) {
                targetLabel.setText(targetDesc == null || targetDesc.isEmpty() ? "自由对话" : targetDesc);
            }
            if (targetDetailLabel != null) {
                targetDetailLabel.setText(detail == null ? "" : detail);
            }
        });
    }

    public void bindAutoContinue(java.util.function.BooleanSupplier getter,
                                 java.util.function.Consumer<Boolean> setter) {
        this.autoContinueGetter = getter;
        this.autoContinueSetter = setter;
        boolean enabled = getter == null || getter.getAsBoolean();
        if (autoContinueCheckBox != null) autoContinueCheckBox.setSelected(enabled);
        updateLoopPolicyLabel();
    }

    /** 注入全链路停止动作（主动分析 + 整理 agent 一起停）。 */
    public void bindStopLoop(Runnable stopAction) {
        this.stopLoopAction = stopAction;
    }

    /** 外部（设置页/applySettings）把 Loop 模式真值同步到本面板勾选框。
     *  setSelected 不触发 ActionEvent，不会反向写回设置页，无循环风险。 */
    public void syncLoopCheckbox(boolean enabled) {
        SwingUtilities.invokeLater(() -> {
            if (autoContinueCheckBox != null) {
                autoContinueCheckBox.setSelected(enabled);
            }
            updateLoopPolicyLabel();
        });
    }

    private void updateLoopPolicyLabel() {
        if (loopPolicyLabel != null) {
            loopPolicyLabel.setText("Loop 模式：" + (autoContinueCheckBox != null && autoContinueCheckBox.isSelected() ? "开" : "关"));
        }
    }

    public void setOrganizerPhase(String phase) {
        boolean running = phase != null && (phase.startsWith("整理中") || phase.startsWith("继续分析"));
        final RoundTag tag = organizerTagOrNow();
        if (com.ai.analyzer.agent.organizer.OrganizerCoordinator.currentRoundRun() != null
                || signaledOrganizerRun != null) {
            lastOrganizerTag = tag;
        }
        SwingUtilities.invokeLater(() -> {
            if (!tagIsCurrent(tag)) return; // 旧项目/旧会话的整理轮迟到：丢弃
            if (phaseLabel != null && phase != null) phaseLabel.setText("阶段：" + phase);
            organizerRunning = running;
            updateStopButtonState();
            if (tokenLabel != null) tokenLabel.setText(TokenUsageTracker.instance().snapshot().summary());
        });
    }

    /** 一轮主动分析开跑时的界面代数（clearGeneration）与项目代数。 */
    private record RoundTag(int clearGen, long epoch) {
    }

    private boolean tagIsCurrent(RoundTag t) {
        return t.clearGen() == clearGeneration
                && (apiClient == null || t.epoch() < 0 || t.epoch() == apiClient.projectEpoch());
    }

    /** 每轮交接 → 开跑时的代数（只保留最近若干轮）。 */
    private final java.util.Map<AgentApiClient.CompletedRun, RoundTag> roundTags =
            java.util.Collections.synchronizedMap(new java.util.LinkedHashMap<>(16, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<AgentApiClient.CompletedRun, RoundTag> e) {
                    return size() > 16;
                }
            });
    /** 最近一次来自整理线程的阶段投递所属轮次（continueWithInstruction 据此丢弃迟到的续跑）。 */
    private volatile RoundTag lastOrganizerTag;
    /** 整理线程投递 sink 时随 runnable 带过来的本轮交接（EDT 上 ThreadLocal 已失效）。 */
    private volatile AgentApiClient.CompletedRun signaledOrganizerRun;

    /** 由工作区在投递整理事件前（仍在整理线程上）调用，把本轮交接带过线程边界。 */
    public void noteOrganizerRun(AgentApiClient.CompletedRun run) {
        if (run != null) signaledOrganizerRun = run;
    }

    /** 整理线程上：取该轮开跑时的代数；EDT 投递时用随 runnable 带过来的交接；其它调用：以调用时刻为准。 */
    private RoundTag organizerTagOrNow() {
        AgentApiClient.CompletedRun run = com.ai.analyzer.agent.organizer.OrganizerCoordinator.currentRoundRun();
        if (run == null) run = signaledOrganizerRun;
        if (run != null) {
            RoundTag tag = roundTags.get(run);
            // 整理线程上但不是本面板当前代发起的轮：视为过期
            return tag != null ? tag : new RoundTag(Integer.MIN_VALUE, Long.MIN_VALUE);
        }
        return new RoundTag(clearGeneration, apiClient != null ? apiClient.projectEpoch() : -1);
    }

    /** 整理 agent 是否正在跑（决定停止按钮是否可用）。 */
    private volatile boolean organizerRunning;
    private JButton stopLoopButton;

    private void updateStopButtonState() {
        if (stopLoopButton != null) {
            stopLoopButton.setVisible(isAnalyzing || organizerRunning);
        }
    }

    public void setLoopRound(int round) {
        SwingUtilities.invokeLater(() -> {
            if (roundLabel != null) roundLabel.setText("轮次：" + Math.max(0, round));
        });
    }

    public void appendOrganizerEvent(String text) {
        if (text == null || text.isBlank()) return;
        final RoundTag tag = organizerTagOrNow();
        SwingUtilities.invokeLater(() -> {
            if (!tagIsCurrent(tag)) return; // clear/切会话/切项目后丢弃过期事件
            String timestamp = java.time.LocalDateTime.now().format(
                    java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"));
            timeline.addOrganizerEvent("[" + timestamp + "] " + text.replaceAll("\\s+", " ").trim());
        });
    }

    public void showOrganizerReport(String markdown, java.nio.file.Path file) {
        if (markdown == null || markdown.isBlank()) return;
        final RoundTag tag = organizerTagOrNow();
        SwingUtilities.invokeLater(() -> {
            if (!tagIsCurrent(tag)) return; // clear/切会话/切项目后丢弃过期报告
            timeline.finishOrganizer();
            timeline.addReport(markdown, file);
            if (tokenLabel != null) tokenLabel.setText(TokenUsageTracker.instance().snapshot().summary());
        });
    }

    /** 刷新会话下拉框（最新在前；选中当前会话）。 */
    private void refreshSessionCombo() {
        if (sessionCombo == null) return;
        updatingSessionCombo = true;
        try {
            sessionCombo.removeAllItems();
            String current = currentSessionId;
            com.ai.analyzer.core.SessionStore.Session toSelect = null;
            com.ai.analyzer.core.SessionStore store = sessionStore();
            for (com.ai.analyzer.core.SessionStore.Session s
                    : store == null ? java.util.List.<com.ai.analyzer.core.SessionStore.Session>of() : store.list()) {
                sessionCombo.addItem(s);
                if (current != null && s.id().equals(current)) toSelect = s;
            }
            sessionCombo.setSelectedItem(toSelect);
        } finally {
            updatingSessionCombo = false;
        }
    }

    /** 切到历史会话：重放该会话的轮次到时间线，并把 agent 切回同一 sessionId 续聊。 */
    private void switchToSession(com.ai.analyzer.core.SessionStore.Session s) {
        if (s == null || apiClient == null) return;
        if (s.id().equals(currentSessionId)) return;
        stopOrganizerIfRunning();
        if (!apiClient.switchSession(s.id())) {
            refreshSessionCombo();
            return;
        }
        clearGeneration++;
        currentSessionId = s.id();
        timeline.clear();
        currentThinking.setLength(0);
        activeRound = 0;
        setLoopRound(0);
        setOrganizerPhase("会话 · " + s.title());
        com.ai.analyzer.core.SessionStore store = sessionStore();
        com.ai.analyzer.core.SessionStore.SessionDetail detail = store == null ? null : store.detail(s.id());
        if (detail != null) {
            replayTurns(detail);
        } else {
            timeline.addSystem("已切换到空会话（" + s.title() + "）");
        }
        if (api != null) api.logging().logToOutput("[Session] 已切换会话: " + s.title());
        notifyStateChanged();
    }

    /** 新会话：不再销毁旧会话（保留在下拉里可切回），只换 sessionId + 清空时间线。 */
    public void startNewSession() {
        clearGeneration++;
        if (isAnalyzing) {
            timeline.addSystem("分析进行中，先停止再新开会话");
            return;
        }
        if (currentWorker != null && !currentWorker.isDone()) {
            if (apiClient != null) {
                apiClient.cancelStreaming();
                apiClient.removeModelBehaviorConsumer(modelBehaviorConsumer);
            }
            analysisRunId++;
            currentWorker.cancel(true);
            isAnalyzing = false;
            notifyStateChanged();
        }
        stopOrganizerIfRunning();
        String title = nextSessionTitle();
        // 只换 sessionId：旧会话的记录与模型上下文都保留，可从下拉切回
        if (apiClient != null) {
            apiClient.cancelStreaming();
        }
        currentSessionId = apiClient != null
                ? apiClient.beginTrackedSession(title) : "untracked-" + java.util.UUID.randomUUID();
        if (currentAssistant != null) {
            currentAssistant.finish();
            currentAssistant = null;
        }
        timeline.clear();
        currentThinking.setLength(0);
        activeRound = 0;
        setLoopRound(0);
        setOrganizerPhase("空闲");
        refreshSessionCombo();
        if (api != null) api.logging().logToOutput("已新开会话（旧会话保留，可从下拉切回）");
        notifyStateChanged();
    }

    private String nextSessionTitle() {
        String target = lastTargetDesc == null ? "" : lastTargetDesc.trim();
        if (target.isEmpty() || "自由对话模式".equals(target)) {
            return "自由对话 " + java.time.LocalTime.now().format(
                    java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
        }
        return target.length() > 40 ? target.substring(0, 39) + "…" : target;
    }

    /** 删除当前选中会话（下拉里选中的那个，不一定是正在聊的）。 */
    private void deleteCurrentSession() {
        Object selected = sessionCombo == null ? null : sessionCombo.getSelectedItem();
        if (!(selected instanceof com.ai.analyzer.core.SessionStore.Session s)) {
            timeline.addSystem("先在下拉里选中要删除的会话");
            return;
        }
        boolean isCurrent = s.id().equals(currentSessionId);
        if (isCurrent && isAnalyzing) {
            timeline.addSystem("正在分析当前会话，先停止再删除");
            return;
        }
        int confirm = javax.swing.JOptionPane.showConfirmDialog(this,
                "删除会话「" + s.title() + "」？不可恢复。", "确认删除",
                javax.swing.JOptionPane.YES_NO_OPTION);
        if (confirm != javax.swing.JOptionPane.YES_OPTION) return;
        deleteSession(s.id());
    }

    /** 删除会话记录及其模型上下文；删的是当前会话时顺延到一个新 id（只换 id，不动其它会话）。 */
    void deleteSession(String sessionId) {
        boolean isCurrent = sessionId.equals(currentSessionId)
                || (apiClient != null && sessionId.equals(apiClient.getCurrentSessionId()));
        if (isCurrent) {
            stopOrganizerIfRunning();
        }
        com.ai.analyzer.core.SessionStore store = sessionStore();
        if (store != null) {
            store.deleteSession(sessionId);
        }
        if (isCurrent) {
            clearGeneration++;
            if (apiClient != null) {
                apiClient.startNewSession();
                currentSessionId = apiClient.getCurrentSessionId();
            } else {
                currentSessionId = null;
            }
            timeline.clear();
            activeRound = 0;
            setLoopRound(0);
            setOrganizerPhase("空闲");
        }
        final AgentApiClient client = apiClient;
        if (client != null) {
            // 删除状态可能要先初始化运行时（MCP 握手），不能放在 EDT
            Thread t = new Thread(() -> client.deleteSessionState(sessionId), "session-state-delete");
            t.setDaemon(true);
            t.start();
        }
        refreshSessionCombo();
    }

    /** 把本轮写进开跑时捕获的 (项目, 会话)——项目/会话中途切换也不会写错地方。 */
    private void recordRunAsync(com.ai.analyzer.project.ProjectContext ctx, String sessionId,
                                String method, String url, String prompt, String result) {
        if (result == null || result.isBlank() || ctx == null || sessionId == null) return;
        Thread t = new Thread(() -> {
            try {
                ctx.sessions().addTurn(sessionId, sessionTitle(method, url), method, url, prompt, result);
            } catch (Exception ignored) {
            }
            SwingUtilities.invokeLater(this::refreshSessionCombo);
        }, "analysis-run-save");
        t.setDaemon(true);
        t.start();
    }

    private String sessionTitle(String method, String url) {
        String target = (method == null ? "" : method + " ") + (url == null ? "" : url);
        if (target.isBlank()) {
            return "自由对话 " + java.time.LocalTime.now().format(
                    java.time.format.DateTimeFormatter.ofPattern("HH:mm"));
        }
        return target.length() > 40 ? target.substring(0, 39) + "…" : target;
    }

    // ================= 模型行为流 =================

    private void handleModelBehavior(String message) {
        if (message == null || message.isEmpty() || currentAssistant == null) return;
        // 消息格式 TYPE|字段…（字段内不含 |，AgentApiClient 已保证）
        String[] parts = message.split("\\|", -1);
        String type = parts[0];
        switch (type) {
            case "ATTEMPT_START" -> {
                // 一次模型调用开始：记录助手块与思考缓冲的回滚检查点
                currentAssistant.checkpointAttempt();
                attemptThinkingLen = currentThinking.length();
            }
            case "RETRYING" -> {
                // 流式连接中断：丢弃本次失败尝试的半截输出，展示重试提示；后续 chunk 从干净状态继续
                String info = parts.length > 1 ? parts[1] : "";
                currentAssistant.rollbackAttempt();
                if (currentThinking.length() > attemptThinkingLen) {
                    currentThinking.setLength(Math.max(0, attemptThinkingLen));
                }
                lastThinkingRenderAt = 0;
                currentAssistant.addRetryNotice("连接中断，正在自动重试：" + info);
            }
            case "THINKING" -> {
                String detail = parts.length > 1 ? parts[1] : "";
                if (detail == null || detail.isEmpty()) return;
                currentThinking.append(detail);
                if (currentThinking.length() > MAX_THINKING_CHARS) {
                    currentThinking.delete(0, currentThinking.length() - MAX_THINKING_CHARS);
                }
                long now = System.currentTimeMillis();
                if (now - lastThinkingRenderAt >= THINKING_RENDER_MS) {
                    lastThinkingRenderAt = now;
                    currentAssistant.setThinking(currentThinking.toString());
                }
            }
            case "TOOL_START" -> {
                // TOOL_START|工具名|参数摘要
                String tool = parts.length > 1 ? parts[1] : "";
                String args = parts.length > 2 ? parts[2] : "";
                currentAssistant.addTool(tool, args, true);
            }
            case "TOOL_END" -> {
                // TOOL_END|工具名|failed|true|false
                String tool = parts.length > 1 ? parts[1] : "";
                boolean failed = parts.length > 3 && Boolean.parseBoolean(parts[3]);
                currentAssistant.addTool(tool, "", false, failed);
            }
            case "TOOL_OUTPUT" -> {
                // TOOL_OUTPUT|工具名|输出全文：挂到最近一次同名工具行，默认折叠
                String tool = parts.length > 1 ? parts[1] : "";
                String output = parts.length > 2 ? parts[2] : "";
                if (!output.isEmpty()) {
                    currentAssistant.addToolOutput(tool, output);
                }
            }
            default -> { }
        }
    }

    private void notifyStateChanged() {
        updateStopButtonState();
        if (stateListener != null) {
            stateListener.onAnalysisStateChanged(isAnalyzing);
        }
    }
}
