package com.ai.analyzer.ui;

import burp.api.montoya.MontoyaApi;
import com.ai.analyzer.core.AgentApiClient;
import com.ai.analyzer.util.MarkdownRenderer;
// import com.example.ai.analyzer.Tools.ToolDefinitions;
// import com.example.ai.analyzer.Tools.ToolExecutor;

import javax.swing.*;
import javax.swing.text.*;
import java.awt.*;
import java.awt.event.KeyEvent;
import java.awt.event.KeyListener;
import java.io.*;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.ArrayList;
import java.util.List;
import burp.api.montoya.http.message.HttpRequestResponse;

public class ChatPanel extends JPanel {
    private final MontoyaApi api;
    private final AgentApiClient apiClient;
    private AIAnalyzerTab analyzerTab; // 保存analyzerTab引用，用于获取API配置
    private JTextPane chatArea;
    private JTextArea inputField;
    private JButton sendButton;
    private JButton clearContextButton;
    private JButton newSessionButton;
    private JButton stopButton;
    private JToggleButton behaviorToggleButton;
    private JScrollPane behaviorScrollPane;
    private JScrollPane chatScrollPane;
    private HttpRequestResponse currentRequest;
    private String lastSentRequestFingerprint;
    private volatile boolean isStreaming = false;
    /** 有尚未落盘的共享历史改动（防抖中）；切项目前据此决定是否 flush。 */
    private volatile boolean saveDirty;
    private volatile SwingWorker<Void, String> currentWorker;
    private volatile int streamRunId = 0;
    /** 本面板当前渲染/保存所对应的项目代数与项目（与 apiClient.projectEpoch() 不一致即需重载） */
    private volatile long boundEpoch;
    private volatile com.ai.analyzer.project.ProjectContext boundProject;
    /** 切换项目前：停流并把待保存的历史写回旧项目（在 bindProject 的调用线程上执行） */
    private final java.util.function.Consumer<com.ai.analyzer.project.ProjectContext> beforeProjectSwitch =
            old -> onBeforeProjectSwitch();
    /** 「模型行为」开关默认打开（见行为按钮初始选中状态），日志收集也必须默认开启 */
    private boolean debugEnabled = true;
    private JTextArea debugLogArea;
    private JScrollPane debugLogScrollPane;
    private int lastSyncedHistorySize = 0;
    /** 上次同步时共享历史的第 0 条；容量满后裁剪最旧条目靠它检测下标漂移 */
    private Object[] lastFirstHistoryEntry;
    private javax.swing.Timer saveDebouncerTimer;
    private final Runnable sharedHistoryListener;
    /** 模型行为订阅（add/remove 成对使用，避免覆盖其他订阅者） */
    private final java.util.function.Consumer<String> modelBehaviorConsumer =
            behavior -> SwingUtilities.invokeLater(() -> handleModelBehavior(behavior));
    /** 进行中的思考增量缓冲（THINKING 为流式增量块，累积后整行重写，避免每块一行刷屏） */
    private final StringBuilder currentThinking = new StringBuilder();
    /** 思考缓冲上限：推理模型一次可能输出数万字符，只保留尾部用于展示/摘要 */
    private static final int MAX_THINKING_CHARS = 8_000;
    /** 思考行渲染节流：每个 token 都改 JTextArea 会把 EDT 打满 */
    private static final long THINKING_RENDER_MS = 200;
    private long lastThinkingRenderAt;
    /** 当前"思考"行在 debugLogArea 文档中的起始偏移，-1 表示当前没有进行中的思考行 */
    private int thinkingLineStart = -1;

    public ChatPanel(MontoyaApi api, AgentApiClient apiClient) {
        this.api = api;
        this.apiClient = apiClient;

        initializeUI();

        bindToClientProject();
        // 同一项目 epoch 只有一个面板从磁盘加载历史，其余面板直接从共享历史渲染（避免重复加载）
        if (apiClient.claimSharedHistoryLoad(boundEpoch)) {
            loadChatHistory();
        }
        syncChatAreaFromSharedHistory();

        sharedHistoryListener = () -> SwingUtilities.invokeLater(() -> {
            if (apiClient.projectEpoch() != boundEpoch) {
                reloadForProject();
            } else {
                syncChatAreaFromSharedHistory();
            }
        });
        apiClient.addChatUiListener(sharedHistoryListener);
        apiClient.addBeforeProjectSwitchListener(beforeProjectSwitch);
        // 面板从窗口层级移除后注销监听，避免 Burp 反复创建编辑器导致监听器/实例泄漏
        addHierarchyListener(e -> {
            if ((e.getChangeFlags() & java.awt.event.HierarchyEvent.DISPLAYABILITY_CHANGED) != 0
                    && !isDisplayable()) {
                dispose();
            }
        });
    }

    private boolean disposed;

    /** 注销共享历史与模型行为监听（幂等，可重复调用）。 */
    public void dispose() {
        if (disposed) return;
        disposed = true;
        if (apiClient != null) {
            // 卸载前把未落盘的内容写回本面板所属项目
            flushPendingSave();
            apiClient.removeChatUiListener(sharedHistoryListener);
            apiClient.removeModelBehaviorConsumer(modelBehaviorConsumer);
            apiClient.removeBeforeProjectSwitchListener(beforeProjectSwitch);
        }
    }

    // ========== 项目绑定 ==========

    private void bindToClientProject() {
        boundEpoch = apiClient.projectEpoch();
        boundProject = apiClient.project();
        chatHistoryFile = fileFor(boundProject);
    }

    private File fileFor(com.ai.analyzer.project.ProjectContext ctx) {
        java.nio.file.Path p = ctx != null ? ctx.chatHistoryFile() : null;
        return p != null ? p.toFile() : defaultChatHistoryFile;
    }

    /**
     * 切换项目前（bindProject 的调用线程，可能不是 EDT）：只做线程安全的事——
     * 有未落盘改动就把当前（旧项目的）共享历史写回旧项目。停流、停定时器、清界面状态都在
     * EDT 上的 {@link #reloadForProject()} 里做；迟到的 done/定时器靠 epoch 比对自行作废。
     */
    private void onBeforeProjectSwitch() {
        if (saveDirty) {
            saveChatHistory();
        }
    }

    /** EDT：有待保存（防抖中）的内容时立即写盘。 */
    private void flushPendingSave() {
        javax.swing.Timer t = saveDebouncerTimer;
        if (t != null && t.isRunning()) {
            t.stop();
        }
        if (saveDirty) {
            saveChatHistory();
        }
    }

    /** 项目 epoch 变化后（EDT）：清掉旧项目的全部面板状态并从新项目重载历史。 */
    private void reloadForProject() {
        javax.swing.Timer t = saveDebouncerTimer;
        if (t != null) t.stop();
        streamRunId++;
        SwingWorker<Void, String> w = currentWorker;
        if (w != null && !w.isDone()) {
            w.cancel(true);
        }
        currentWorker = null;
        isStreaming = false;
        if (sendButton != null) sendButton.setEnabled(true);
        if (stopButton != null) stopButton.setEnabled(false);
        apiClient.removeModelBehaviorConsumer(modelBehaviorConsumer);
        currentRequest = null;
        lastSentRequestFingerprint = null;
        currentThinking.setLength(0);
        thinkingLineStart = -1;
        lastThinkingRenderAt = 0;
        if (debugLogArea != null) debugLogArea.setText("");
        bindToClientProject();
        lastSyncedHistorySize = 0;
        lastFirstHistoryEntry = null;
        chatArea.setText("");
        resetDefaultParagraphAlignment();
        if (apiClient.claimSharedHistoryLoad(boundEpoch)) {
            loadChatHistory();
        }
        syncChatAreaFromSharedHistory();
    }
    
    /**
     * 设置analyzerTab引用，用于动态更新API配置
     */
    public void setAnalyzerTab(AIAnalyzerTab analyzerTab) {
        this.analyzerTab = analyzerTab;
        // ChatPanel 不再维护“启用网络搜索”GUI，统一从 analyzerTab 配置读取
    }
    
    /**
     * 更新API配置（从analyzerTab获取最新的配置）
     */
    private void updateApiConfig() {
        if (analyzerTab != null) {
            apiClient.setApiUrl(analyzerTab.getApiUrl());
            apiClient.setApiKey(analyzerTab.getApiKey());
            apiClient.setModel(analyzerTab.getModel());
            apiClient.setEnableSearch(analyzerTab.isEnableSearch());
            // 工作区由项目绑定（bindProject）决定；不要在这里推 workplace——
            // 旧实现会把设置页里尚未保存的输入框值推成全局工作区。
            apiClient.setEnableSkills(analyzerTab.isEnableSkills());
            apiClient.setSkillsDirectoryPath(analyzerTab.getSkillsDirectoryPath());
        } else {
            // 如果没有analyzerTab，保留当前apiClient中的搜索配置
        }
    }

    private void initializeUI() {
        setLayout(new BorderLayout());
        setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        // 创建主分割面板（聊天区域和debug日志区域）
        JSplitPane mainSplitPane = new JSplitPane(JSplitPane.VERTICAL_SPLIT);
        mainSplitPane.setDividerLocation(400);

        // 创建聊天区域（强制文本换行，禁止水平滚动）
        chatArea = new JTextPane() {
            @Override
            public boolean getScrollableTracksViewportWidth() {
                return true;
            }
        };
        chatArea.setEditable(false);
        chatArea.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        applyEditorTheme(chatArea);
        chatScrollPane = new JScrollPane(chatArea);
        chatScrollPane.setVerticalScrollBarPolicy(JScrollPane.VERTICAL_SCROLLBAR_ALWAYS);
        chatScrollPane.setHorizontalScrollBarPolicy(JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        
        // 创建debug日志区域（默认显示，作为模型行为/调试流）
        debugLogArea = new JTextArea();
        debugLogArea.setEditable(false);
        debugLogArea.setFont(createLogFont());
        applyEditorTheme(debugLogArea);
        debugLogArea.setRows(5);
        debugLogScrollPane = new JScrollPane(debugLogArea);
        debugLogScrollPane.setBorder(BorderFactory.createTitledBorder("模型行为 / 调试日志"));
        debugLogScrollPane.setPreferredSize(new Dimension(0, 150));
        behaviorScrollPane = debugLogScrollPane;
        
        mainSplitPane.setTopComponent(chatScrollPane);
        mainSplitPane.setBottomComponent(debugLogScrollPane);

        // 创建输入区域
        JPanel inputPanel = new JPanel(new BorderLayout(8, 5));

        // 顶部工具按钮面板（会话级操作；发送/停止在输入框右侧竖排）
        JPanel topPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));

        newSessionButton = new JButton("＋ 新会话");
        newSessionButton.setToolTipText("新开一个会话：换新的会话 id 从头开始（当前聊天记录会清空；长期记忆保留）");
        newSessionButton.addActionListener(e -> newSession());
        UIStyles.styleSecondary(newSessionButton);

        clearContextButton = new JButton("清空上下文");
        clearContextButton.addActionListener(e -> clearContext());
        UIStyles.styleSecondary(clearContextButton);

        behaviorToggleButton = new JToggleButton("模型行为", true);
        behaviorToggleButton.setToolTipText("显示/隐藏模型思考与工具调用实时流");
        UIStyles.styleToggle(behaviorToggleButton);
        behaviorToggleButton.addActionListener(e -> toggleBehaviorPanel());

        topPanel.add(newSessionButton);
        topPanel.add(clearContextButton);
        topPanel.add(behaviorToggleButton);

        inputPanel.add(topPanel, BorderLayout.NORTH);

        // 输入框（多行自动换行，Enter发送，Shift+Enter换行）
        inputField = new JTextArea(2, 0);
        inputField.setLineWrap(true);
        inputField.setWrapStyleWord(true);
        inputField.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        applyEditorTheme(inputField);
        inputField.addKeyListener(new KeyListener() {
            @Override
            public void keyTyped(KeyEvent e) {}

            @Override
            public void keyPressed(KeyEvent e) {
                if (e.getKeyCode() == KeyEvent.VK_ENTER && !e.isShiftDown()) {
                    e.consume();
                    sendMessage();
                }
            }

            @Override
            public void keyReleased(KeyEvent e) {}
        });
        
        JScrollPane inputScrollPane = new JScrollPane(inputField);
        inputScrollPane.setHorizontalScrollBarPolicy(JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        inputScrollPane.setVerticalScrollBarPolicy(JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED);
        inputScrollPane.setBorder(UIStyles.scrollBorder());
        
        final JScrollPane finalInputScrollPane = inputScrollPane;
        final JPanel finalInputPanel = inputPanel;
        inputField.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            private void adjustHeight() {
                SwingUtilities.invokeLater(() -> {
                    int lineCount = inputField.getLineCount();
                    int rows = Math.min(Math.max(lineCount, 2), 8);
                    int lineHeight = inputField.getFontMetrics(inputField.getFont()).getHeight();
                    int newHeight = rows * lineHeight + 8;
                    finalInputScrollPane.setPreferredSize(new Dimension(0, newHeight));
                    finalInputPanel.revalidate();
                });
            }
            @Override
            public void insertUpdate(javax.swing.event.DocumentEvent e) { adjustHeight(); }
            @Override
            public void removeUpdate(javax.swing.event.DocumentEvent e) { adjustHeight(); }
            @Override
            public void changedUpdate(javax.swing.event.DocumentEvent e) { adjustHeight(); }
        });
        
        inputPanel.add(inputScrollPane, BorderLayout.CENTER);

        // 底部操作栏：发送（主按钮）/ 停止（危险，输出中启用），与全局 UIStyles 风格统一
        JPanel actionBar = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 2));
        stopButton = new JButton("停止");
        stopButton.setToolTipText("中断当前流式输出");
        stopButton.addActionListener(e -> stopStreaming());
        stopButton.setEnabled(false);
        UIStyles.styleSecondary(stopButton);
        actionBar.add(stopButton);

        sendButton = new JButton("发送");
        sendButton.addActionListener(e -> sendMessage());
        UIStyles.styleSecondary(sendButton);
        actionBar.add(sendButton);

        inputPanel.add(actionBar, BorderLayout.SOUTH);

        add(mainSplitPane, BorderLayout.CENTER);
        add(inputPanel, BorderLayout.SOUTH);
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
            Font font = new Font(name, Font.PLAIN, 11);
            if (font.canDisplayUpTo(sample) < 0) {
                return font;
            }
        }
        return new Font(Font.SANS_SERIF, Font.PLAIN, 11);
    }
    
    /**
     * 执行渲染并智能滚动：仅当用户本来就位于底部附近时才自动滚到底部，
     * 避免流式输出时把正在向上阅读的用户拽回底部。
     */
    private void renderPreservingScroll(Runnable render) {
        if (chatScrollPane == null) {
            render.run();
            return;
        }
        JScrollBar vbar = chatScrollPane.getVerticalScrollBar();
        boolean atBottom = vbar.getMaximum() - vbar.getValue() - vbar.getVisibleAmount() < 80;
        int prevValue = vbar.getValue();
        render.run();
        if (atBottom) {
            chatArea.setCaretPosition(chatArea.getDocument().getLength());
        } else {
            vbar.setValue(prevValue);
        }
    }

    /**
     * 添加debug日志（内部使用当前时间戳）
     */
    private void debugLog(String message) {
        debugLog(java.time.LocalDateTime.now().format(
                java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss.SSS")), message);
    }

    private void debugLog(String timestamp, String message) {
        debugLog(timestamp, message, message);
    }

    /**
     * @param panelText  写进本面板调试区的全文（只在本机 UI 可见）
     * @param outputText 写进 Burp Output 的摘要：只允许事件类型/工具名/长度，
     *                   绝不能含参数、思考、报文（常带 Cookie/Authorization，Output 会被导出/共享）
     */
    private void debugLog(String timestamp, String panelText, String outputText) {
        String message = panelText;
        if (debugEnabled) {
            String logMessage = "[" + timestamp + "] " + message + "\n";

            SwingUtilities.invokeLater(() -> {
                try {
                    javax.swing.text.Document doc = debugLogArea.getDocument();
                    // 行为面板开着时长会话无限增长：超过上限丢前半段
                    if (doc.getLength() > 300_000) {
                        doc.remove(0, doc.getLength() / 2);
                    }
                } catch (Exception ignored) {
                }
                debugLogArea.append(logMessage);
                debugLogArea.setCaretPosition(debugLogArea.getDocument().getLength());
            });
            if (outputText != null && !outputText.isEmpty()) {
                api.logging().logToOutput("[AI助手-Debug] " + outputText);
            }
        }
    }
    
    /**
     * 切换模型行为/调试日志面板显示
     */
    private void toggleBehaviorPanel() {
        debugEnabled = behaviorToggleButton.isSelected();
        behaviorScrollPane.setVisible(debugEnabled);
        revalidate();
        repaint();
    }

    /**
     * 模型行为流：TYPE|字段…（THINKING / TOOL_START|名|参数 / TOOL_END|名|failed|布尔）
     */
    private void handleModelBehavior(String message) {
        if (message == null || message.isEmpty()) return;
        String[] parts = message.split("\\|", -1);
        String type = parts[0];
        String detail = parts.length > 1 ? parts[1] : "";
        String timestamp = java.time.LocalDateTime.now().format(
                java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"));
        switch (type) {
            case "THINKING" -> {
                // 流式增量块：累积到当前"思考"行并整行重写，而不是每块新起一行
                if (detail != null && !detail.isEmpty()) {
                    currentThinking.append(detail);
                    if (currentThinking.length() > MAX_THINKING_CHARS) {
                        currentThinking.delete(0, currentThinking.length() - MAX_THINKING_CHARS);
                    }
                    long now = System.currentTimeMillis();
                    if (now - lastThinkingRenderAt >= THINKING_RENDER_MS) {
                        lastThinkingRenderAt = now;
                        renderThinkingLine(timestamp);
                    }
                }
            }
            case "TOOL_START" -> {
                flushThinking();
                String args = parts.length > 2 ? parts[2] : "";
                debugLog(timestamp, "调用工具: " + detail
                        + (args.isBlank() ? "" : "  参数: " + abbreviateForLog(args)),
                        "调用工具: " + detail + (args.isBlank() ? "" : "（参数 " + args.length() + " 字符）"));
            }
            case "TOOL_END" -> {
                flushThinking();
                boolean failed = parts.length > 3 && Boolean.parseBoolean(parts[3]);
                debugLog(timestamp, (failed ? "工具失败: " : "工具完成: ") + detail,
                        (failed ? "工具失败: " : "工具完成: ") + detail);
            }
            case "TOOL_OUTPUT" -> {
                // 输出全文只进主动面板的工具行折叠区；侧栏日志不刷（会淹掉正常事件）
            }
            default -> {
                flushThinking();
                debugLog(timestamp, detail, "事件 " + type + "（" + (detail == null ? 0 : detail.length()) + " 字符）");
            }
        }
    }

    private static String abbreviateForLog(String s) {
        if (s == null) return "";
        return s.length() <= 300 ? s : s.substring(0, 299) + "…";
    }

    /** 把累积的思考缓冲渲染为一行（首次追加，后续整行重写），不刷 Burp Output */
    private void renderThinkingLine(String timestamp) {
        if (!debugEnabled) return;
        String compact = currentThinking.toString().replaceAll("\\s+", " ").trim();
        if (compact.length() > 200) {
            compact = compact.substring(0, 200) + "...";
        }
        String line = "[" + timestamp + "] 🧠 思考: " + compact;
        try {
            javax.swing.text.Document doc = debugLogArea.getDocument();
            if (thinkingLineStart < 0) {
                thinkingLineStart = doc.getLength();
                doc.insertString(doc.getLength(), line + "\n", null);
            } else {
                doc.remove(thinkingLineStart, doc.getLength() - thinkingLineStart);
                doc.insertString(thinkingLineStart, line + "\n", null);
            }
        } catch (Exception e) {
            thinkingLineStart = -1;
        }
        debugLogArea.setCaretPosition(debugLogArea.getDocument().getLength());
    }

    /** 思考段落结束：固化当前行，重置缓冲 */
    private void flushThinking() {
        if (currentThinking.length() > 0) {
            // 节流期间最后一次增量可能还没画出来，这里补一次
            renderThinkingLine(java.time.LocalDateTime.now().format(
                    java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss")));
            if (debugEnabled) {
                // Burp Output 只记长度：思考内容可能复述报文/凭据，全文只在本面板调试区显示
                api.logging().logToOutput("[AI助手-Debug] 思考 " + currentThinking.length() + " 字符");
            }
        }
        currentThinking.setLength(0);
        thinkingLineStart = -1;
        lastThinkingRenderAt = 0;
    }

    private void sendMessage() {
        if (isStreaming) return;

        // 侧栏与主动分析共用 AgentApiClient，并发会互相覆盖 consumer。
        // 客户端已做单飞拦截，这里先给出干净提示，避免用户先发出消息再报错。
        if (apiClient != null && apiClient.isAnalysisInFlight()) {
            appendToChat("系统", AgentApiClient.CONCURRENT_ANALYSIS_MESSAGE, false);
            return;
        }
        
        String message = inputField.getText().trim();
        
        // 如果没有用户输入，使用默认分析提示
        String finalMessage = message.isEmpty() ? "请分析当前请求的安全风险" : message;
        
        if (message.isEmpty()) {
            // 让"空输入 → 默认提示词"这个隐含行为可见，而不是静默发生
            appendToChat("系统", "输入为空，已使用默认提示词: " + finalMessage, false);
        } else {
            appendToChatAndShare("你", message, true);
        }
        
        inputField.setText("");
        
        // 开始流式输出
        isStreaming = true;
        final int runId = ++streamRunId;
        sendButton.setEnabled(false);
        stopButton.setEnabled(true);
        
        // 检查HTTP内容是否过长，提前通知用户（仅在本轮会发送请求详情时提示）
        String currentFingerprint = buildRequestFingerprint(currentRequest);
        boolean shouldSendRequestPayload = currentRequest != null
                && (currentFingerprint == null || !currentFingerprint.equals(lastSentRequestFingerprint));
        if (currentRequest != null && !shouldSendRequestPayload) {
            //appendToChat("系统", "当前请求响应与上次一致，本轮仅发送新增问题。", false);
        }
        if (shouldSendRequestPayload) {
            int totalLength = 0;
            if (currentRequest.request() != null) {
                totalLength += currentRequest.request().toByteArray().getBytes().length;
            }
            if (currentRequest.response() != null) {
                totalLength += currentRequest.response().toByteArray().getBytes().length;
            }
            if (totalLength > com.ai.analyzer.util.HttpFormatter.DEFAULT_MAX_LENGTH) {
                appendToChat("系统", "HTTP内容过长（" + totalLength + " 字符），完整报文将缓存，提示词仅含预览与 fileId", false);
            }
        }
        
        final long runEpoch = boundEpoch;
        currentWorker = new SwingWorker<Void, String>() {
            private StringBuilder fullResponse = new StringBuilder();
            private int aiMessageStartPos = -1; // 记录AI消息开始位置

            @Override
            protected Void doInBackground() throws Exception {
                try {
                    // 构建上下文
                    StringBuilder contextBuilder = new StringBuilder();
                    //contextBuilder.append("重要提示：请先仔细分析提供的HTTP请求和响应，给出详细的安全分析报告。只有在确实需要时（如获取更多信息、构造测试payload等）才调用工具。不要随意调用编码/解码工具。\n\n");
                    
                    // 添加当前请求信息（如果有）
                    if (currentRequest != null) {
                        contextBuilder.append("当前请求信息：\n");
                        // 使用UTF-8编码正确解析中文字符
                        byte[] requestBytes = currentRequest.request().toByteArray().getBytes();
                        String requestStr = new String(requestBytes, java.nio.charset.StandardCharsets.UTF_8);
                        contextBuilder.append("请求：\n").append(requestStr).append("\n\n");
                        
                        if (currentRequest.response() != null) {
                            byte[] responseBytes = currentRequest.response().toByteArray().getBytes();
                            String responseStr = new String(responseBytes, java.nio.charset.StandardCharsets.UTF_8);
                            contextBuilder.append("响应：\n").append(responseStr).append("\n\n");
                        } else {
                            contextBuilder.append("注意：当前只有请求信息，没有响应信息。\n\n");
                        }
                    } else {
                        // 没有请求时，提供上下文引导
                        contextBuilder.append("【当前模式：自由对话】\n");
                        contextBuilder.append("当前没有关联的HTTP请求。你可以：\n");
                        contextBuilder.append("1. 使用 get_proxy_http_history 获取最近的代理历史，分析其中的请求\n");
                        contextBuilder.append("2. 使用 get_proxy_http_history_regex 按关键词搜索特定请求\n");
                        contextBuilder.append("3. 直接咨询安全测试相关问题\n");
                        contextBuilder.append("4. 请求我帮你构造特定的测试 payload\n\n");
                    }
                    
                    // 注意：聊天历史由 LangChain4j 的 chatMemory 自动管理，不需要手动添加到上下文
                    contextBuilder.append("用户问题：").append(finalMessage);

                    // 在调用API前更新配置
                    updateApiConfig();
                    
                    debugLog("开始调用AI API");
                    // 只记长度：上下文含完整报文（Cookie/Authorization），不能写进 Burp Output
                    debugLog("用户消息长度: " + finalMessage.length() + " 字符");
                    debugLog("API URL: " + apiClient.getApiUrl());
                    debugLog("API Key: " + (apiClient.getApiKey().isEmpty() ? "未设置" : "已设置"));
                    debugLog("上下文长度: " + contextBuilder.length() + " 字符");
                    
                    // 先在UI中添加AI助手前缀（只添加一次），必须同步完成，避免首批 chunk 早于 startPos。
                    SwingUtilities.invokeAndWait(() -> {
                        try {
                            StyledDocument doc = chatArea.getStyledDocument();
                            Style senderStyle = doc.addStyle("sender", null);
                            StyleConstants.setBold(senderStyle, true);
                            StyleConstants.setForeground(senderStyle, new Color(45, 108, 223));
                            StyleConstants.setBackground(senderStyle, UIStyles.AI_MSG_BG);

                            int start = doc.getLength();
                            doc.insertString(doc.getLength(), "AI助手: \n", senderStyle);
                            aiMessageStartPos = doc.getLength(); // 记录AI消息内容开始位置
                            Style para = doc.addStyle("aiMsgPara", null);
                            StyleConstants.setAlignment(para, StyleConstants.ALIGN_LEFT);
                            doc.setParagraphAttributes(start, doc.getLength() - start, para, true);
                        } catch (Exception e) {
                            api.logging().logToError("添加AI助手前缀失败: " + e.getMessage());
                        }
                    });
                    
                    final long[] lastRenderTime = {0L};
                    final long RENDER_INTERVAL_MS = 60;

                    api.logging().logToOutput("[ChatPanel] 开始调用analyzeRequestStream");
                    apiClient.setSystemNoticeConsumer(systemNotice ->
                        SwingUtilities.invokeLater(() -> appendToChat("系统", systemNotice, false))
                    );
                    apiClient.addModelBehaviorConsumer(modelBehaviorConsumer);

                    java.util.function.Consumer<String> chunkHandler = chunk -> {
                        if (isCancelled() || !isStreaming || runId != streamRunId) return;
                        fullResponse.append(chunk);

                        long now = System.currentTimeMillis();

                        if (now - lastRenderTime[0] < RENDER_INTERVAL_MS) return;
                        lastRenderTime[0] = now;
                        // 必须整段重解析，不能只 append 本次新增的片段：
                        // Markdown 表格要求「表头 + 分隔行」同时存在才能被识别成 TableBlock，
                        // 单独解析一个分片只会退化成带竖线的纯文本（表头还会被吞进不可见的内嵌组件）。
                        final String snapshot = fullResponse.toString();

                        SwingUtilities.invokeLater(() -> {
                            if (isCancelled() || !isStreaming || runId != streamRunId) return;
                            try {
                                renderPreservingScroll(() ->
                                        MarkdownRenderer.appendMarkdownStreaming(
                                                chatArea, snapshot, aiMessageStartPos));
                            } catch (Exception e) {
                                api.logging().logToError("流式Markdown渲染失败: " + e.getMessage());
                            }
                        });
                    };

                    try {
                        apiClient.setRequireConfirmHandler((toolName, summary) -> true);
                        if (shouldSendRequestPayload && currentRequest != null) {
                            apiClient.analyzeRequestStream(currentRequest, finalMessage, chunkHandler);
                            lastSentRequestFingerprint = currentFingerprint;
                        } else {
                            apiClient.analyzeRequestStream("", finalMessage, chunkHandler);
                        }
                    } finally {
                        apiClient.setSystemNoticeConsumer(null);
                        apiClient.removeModelBehaviorConsumer(modelBehaviorConsumer);
                    }
                    
                    debugLog("AI API调用完成，fullResponse长度: " + fullResponse.length());
                    
                    // 流结束：用完整内容做最后一次整体渲染。
                    // appendMarkdownStreaming 会替换 aiMessageStartPos 之后的全部内容，
                    // 所以流末尾那个没有 '\n' 结尾的半行也会被正确补上，无需再单独 append tail。
                    final String finalContent = fullResponse.toString();
                    if (!finalContent.isEmpty() && !isCancelled() && runId == streamRunId) {
                        SwingUtilities.invokeLater(() -> {
                            if (isCancelled() || runId != streamRunId) return;
                            renderPreservingScroll(() ->
                                    MarkdownRenderer.appendMarkdownStreaming(
                                            chatArea, finalContent, aiMessageStartPos));
                        });
                    }
                } catch (Exception e) {
                    if (isCancelled() || runId != streamRunId) return null;
                    SwingUtilities.invokeLater(() -> {
                        appendToChat("AI助手", "抱歉，处理请求时出现错误: " + e.getMessage(), false);
                    });
                }
                return null;
            }

            @Override
            protected void done() {
                try {
                    get(); // 检查是否有异常
                    // 迟到的 done（切过项目/会话）不得写进新项目的历史
                    if (runId != streamRunId || runEpoch != apiClient.projectEpoch()) return;
                    api.logging().logToOutput("[ChatPanel] SwingWorker done()被调用");
                    api.logging().logToOutput("[ChatPanel] fullResponse最终长度: " + fullResponse.length());
                    
                    if (!isCancelled()) {
                        addToSharedHistory("AI助手", fullResponse.toString(), false);
                        // 流式内容已经直接渲染进 chatArea 了。addToSharedHistory 故意不推进游标
                        // （否则普通消息在 listener 触发的 sync 里会被跳过），所以这里必须显式补上，
                        // 否则 addChatUiEntry 触发的 sharedHistoryListener 会把同一条回复再追加一遍。
                        lastSyncedHistorySize = apiClient.getSharedChatUiHistorySize();
                        lastFirstHistoryEntry = lastSyncedHistorySize > 0
                                ? apiClient.getSharedChatUiHistoryEntry(0) : null;
                        debouncedSave();
                    }
                    
                    // 流式输出已完成，最后一次整体渲染已在上方完成，这里不再重复渲染
                } catch (Exception e) {
                    if (!isCancelled() && runId == streamRunId) {
                        SwingUtilities.invokeLater(() -> {
                            appendToChat("AI助手", "抱歉，处理请求时出现错误: " + e.getMessage(), false);
                        });
                    }
                } finally {
                    if (runId == streamRunId) {
                        isStreaming = false;
                    }
                    aiMessageStartPos = -1; // 重置位置
                    // 恢复按钮状态
                    SwingUtilities.invokeLater(() -> {
                        if (runId == streamRunId) {
                            sendButton.setEnabled(true);
                            stopButton.setEnabled(false);
                        }
                    });
                }
            }
        };

        currentThinking.setLength(0);
        thinkingLineStart = -1;
        currentWorker.execute();
    }

    private void stopStreaming() {
        if (currentWorker != null && !currentWorker.isDone()) {
            // 先取消流式输出连接
            if (apiClient != null) {
                apiClient.cancelStreaming();
            }
            streamRunId++;
            // 然后取消 SwingWorker
            currentWorker.cancel(true);
            isStreaming = false;
            sendButton.setEnabled(true);
            stopButton.setEnabled(false);
            // 思考增量可能停在半行：先落盘再清空，避免下一轮把旧思考拼到新输出前
            flushThinking();
            appendToChatAndShare("AI助手", "[输出已中断]", false);
        }
    }

    private void appendToChat(String sender, String message, boolean isUser) {
        try {
            renderPreservingScroll(() -> {
                StyledDocument doc = chatArea.getStyledDocument();
                boolean isSystem = sender != null && sender.contains("系统");

                if (isUser) {
                    // 用户消息：右对齐浅蓝色气泡块（浅色底 + 深色文字）
                    Style bubble = doc.addStyle("userBubble", null);
                    StyleConstants.setForeground(bubble, new Color(25, 48, 90));
                    StyleConstants.setBackground(bubble, UIStyles.USER_MSG_BG);
                    StyleConstants.setFontSize(bubble, 13);
                    try {
                        int start = doc.getLength();
                        doc.insertString(start, message, bubble);
                        doc.insertString(doc.getLength(), "\n", bubble);
                        Style para = doc.addStyle("userBubblePara", null);
                        StyleConstants.setAlignment(para, StyleConstants.ALIGN_RIGHT);
                        doc.setParagraphAttributes(start, doc.getLength() - start, para, false);
                    } catch (BadLocationException ex) {
                        throw new RuntimeException(ex);
                    }
                } else {
                    Style senderStyle = doc.addStyle("sender", null);
                    StyleConstants.setBold(senderStyle, true);
                    StyleConstants.setForeground(senderStyle,
                            isSystem ? UIStyles.SYSTEM_MSG_FG : new Color(45, 108, 223));
                    if (isSystem) {
                        StyleConstants.setItalic(senderStyle, true);
                    }

                    Style messageStyle = doc.addStyle("message", null);
                    Color textColor = UIManager.getColor("TextArea.foreground");
                    StyleConstants.setForeground(messageStyle, textColor != null ? textColor : Color.BLACK);
                    if (isSystem) {
                        StyleConstants.setItalic(messageStyle, true);
                        StyleConstants.setForeground(messageStyle, UIStyles.SYSTEM_MSG_FG);
                    }

                    try {
                        int start = doc.getLength();
                        doc.insertString(start, sender + ": ", senderStyle);
                        doc.insertString(doc.getLength(), message, messageStyle);
                        doc.insertString(doc.getLength(), "\n\n", messageStyle);
                        // 显式恢复左对齐，避免被上一条用户气泡的 ALIGN_RIGHT 段落属性继承
                        Style aiPara = doc.addStyle("aiMsgPara", null);
                        StyleConstants.setAlignment(aiPara, StyleConstants.ALIGN_LEFT);
                        doc.setParagraphAttributes(start, doc.getLength() - start, aiPara, true);
                    } catch (BadLocationException ex) {
                        throw new RuntimeException(ex);
                    }
                }
            });
        } catch (Exception e) {
            api.logging().logToError("添加聊天消息失败: " + e.getMessage());
        }
    }

    private void appendToChatAndShare(String sender, String message, boolean isUser) {
        // 先入共享历史，再统一由 sync 渲染，避免手动渲染与异步 listener 重复/竞态（插件重载后首次发送曾被误清空）
        addToSharedHistory(sender, message, isUser);
        syncChatAreaFromSharedHistory();
        debouncedSave();
    }

    /** 重置文档默认段落属性为左对齐（setText("") 不会清除段落属性残留，导致后续 AI 输出继承右对齐） */
    private void resetDefaultParagraphAlignment() {
        try {
            StyledDocument doc = chatArea.getStyledDocument();
            Style defPara = doc.addStyle("defLeftAligned", null);
            StyleConstants.setAlignment(defPara, StyleConstants.ALIGN_LEFT);
            doc.setParagraphAttributes(0, 0, defPara, false);
            doc.setParagraphAttributes(0, doc.getLength(), defPara, true);
        } catch (Exception ignored) { }
    }

    private void addToSharedHistory(String sender, String content, boolean isUser) {
        apiClient.addChatUiEntry(sender, content, isUser);
        // 注意：这里**不能**推进 lastSyncedHistorySize。
        // 它是「已渲染到哪一条」的游标，由 syncChatAreaFromSharedHistory() 在渲染后自行推进。
        // 曾经在此处同步赋值，导致紧随其后的 sync 直接命中
        // 「currentSize <= lastSyncedHistorySize」提前 return，
        // 消息已写入共享历史与历史文件、却从不渲染——只有重载插件后
        // loadChatHistory() 重新读文件才能看到，表现为「发出去的消息不显示」。
    }

    private void debouncedSave() {
        saveDirty = true;
        if (saveDebouncerTimer != null) {
            saveDebouncerTimer.restart();
        } else {
            saveDebouncerTimer = new javax.swing.Timer(2000, e -> {
                saveDebouncerTimer.stop();
                saveChatHistory();
            });
            saveDebouncerTimer.setRepeats(false);
            saveDebouncerTimer.start();
        }
    }

    private void syncChatAreaFromSharedHistory() {
        int currentSize = apiClient.getSharedChatUiHistorySize();
        resetDefaultParagraphAlignment();

        // 共享历史上限 MAX_SHARED_UI_HISTORY，超出后 addChatUiEntry 会裁掉最旧条目，
        // 此时下标发生偏移，游标会比列表更长。若不处理，currentSize <= lastSyncedHistorySize
        // 会永久成立，后续消息再也不渲染。容量满后长度恒为 200，不能只比较长度，
        // 还要比较第 0 条是否变化，变了就整体重建一次。
        Object[] firstEntry = currentSize > 0 ? apiClient.getSharedChatUiHistoryEntry(0) : null;
        boolean shifted = lastFirstHistoryEntry != null
                && !java.util.Objects.deepEquals(firstEntry, lastFirstHistoryEntry);
        if (currentSize < lastSyncedHistorySize || shifted) {
            lastSyncedHistorySize = 0;
            try {
                chatArea.setText("");
            } catch (Exception ignored) { }
        }
        lastFirstHistoryEntry = firstEntry;

        if (currentSize <= lastSyncedHistorySize) return;
        for (int i = lastSyncedHistorySize; i < currentSize; i++) {
            Object[] entry = apiClient.getSharedChatUiHistoryEntry(i);
            if (entry == null || entry.length < 3) continue;
            String sender = (String) entry[0];
            String content = (String) entry[1];
            boolean isUser = (Boolean) entry[2];
            if (content == null) continue;
            if (isTestHistoryArtifact(content)) continue;
            if ("AI助手".equals(sender) && content.length() > 100) {
                appendMarkdownToChat(sender, content);
            } else {
                appendToChat(sender, content, isUser);
            }
        }
        lastSyncedHistorySize = currentSize;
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

    private void clearContext() {
        // 清空聊天记录不可撤销，先确认（若正在输出，提示会更明确）
        String confirmMessage = currentWorker != null && !currentWorker.isDone()
                ? "正在流式输出中。确定要停止输出并清空全部聊天记录吗？"
                : "确定要清空全部聊天记录吗？此操作不可撤销。";
        int choice = JOptionPane.showConfirmDialog(this, confirmMessage, "清空聊天记录",
                JOptionPane.OK_CANCEL_OPTION, JOptionPane.WARNING_MESSAGE);
        if (choice != JOptionPane.OK_OPTION) {
            return;
        }
        // 如果正在输出，先停止
        if (currentWorker != null && !currentWorker.isDone()) {
            // apiClient.clearContext() 内部会先调用 cancelStreaming()
            streamRunId++;
            currentWorker.cancel(true);
            isStreaming = false;
            sendButton.setEnabled(true);
            stopButton.setEnabled(false);
        }
        
        apiClient.clearSharedChatUiHistory();
        lastSyncedHistorySize = 0;
        lastFirstHistoryEntry = null;
        flushThinking();
        chatArea.setText("");
        resetDefaultParagraphAlignment();
        deleteChatHistoryFile();
        if (saveDebouncerTimer != null) saveDebouncerTimer.stop();
        apiClient.clearContext();
        lastSentRequestFingerprint = null;
        api.logging().logToOutput("聊天上下文已清空");
    }

    /** 新开一个会话：销毁旧 Agent 会话，清空聊天记录与共享历史 */
    private void newSession() {
        if (currentWorker != null && !currentWorker.isDone()) {
            streamRunId++;
            currentWorker.cancel(true);
            isStreaming = false;
            sendButton.setEnabled(true);
            stopButton.setEnabled(false);
        }
        apiClient.startNewSession();
        apiClient.clearSharedChatUiHistory();
        lastSyncedHistorySize = 0;
        lastFirstHistoryEntry = null;
        flushThinking();
        chatArea.setText("");
        resetDefaultParagraphAlignment();
        deleteChatHistoryFile();
        if (saveDebouncerTimer != null) saveDebouncerTimer.stop();
        lastSentRequestFingerprint = null;
        api.logging().logToOutput("已新开会话");
    }

    public void setCurrentRequest(HttpRequestResponse request) {
        this.currentRequest = request;
        if (request == null) {
            lastSentRequestFingerprint = null;
        }
    }

    public HttpRequestResponse getCurrentRequest() {
        return currentRequest;
    }

    private String buildRequestFingerprint(HttpRequestResponse request) {
        if (request == null) return null;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            if (request.request() != null) {
                digest.update(request.request().toByteArray().getBytes());
            }
            if (request.response() != null) {
                digest.update(request.response().toByteArray().getBytes());
            }
            return Base64.getEncoder().encodeToString(digest.digest());
        } catch (Exception e) {
            api.logging().logToError("计算请求指纹失败: " + e.getMessage());
            return null;
        }
    }

    public void notifyRequestUpdated(HttpRequestResponse request) {
        setCurrentRequest(request);
    }

    /**
     * 批量分析入口：把收藏的 N 条报文拼成一条提示词，复用现有流式发送链路。
     * 报文全文作为用户消息文本进入上下文，当前请求上下文保持不变。
     */
    public void sendBatchAnalysis(java.util.List<HttpRequestResponse> items) {
        if (isStreaming || items == null || items.isEmpty()) {
            return;
        }
        String batchPrompt = com.ai.analyzer.util.BatchPromptBuilder.buildBatchAnalysisPrompt(items);
        if (batchPrompt.isEmpty()) {
            return;
        }
        inputField.setText(batchPrompt);
        sendMessage();
    }
    
    /**
     * 处理工具调用
     */
    /* Tools call 相关代码已注释
    private void handleToolCall(AgentApiClient.ToolCall toolCall) {
        api.logging().logToOutput("[ChatPanel] ========== 收到工具调用 ==========");
        api.logging().logToOutput("[ChatPanel] 工具调用ID: " + toolCall.getId());
        api.logging().logToOutput("[ChatPanel] 工具名称: " + toolCall.getName());
        api.logging().logToOutput("[ChatPanel] 工具参数原始值: " + toolCall.getArguments());
        api.logging().logToOutput("[ChatPanel] 工具参数是否为null: " + (toolCall.getArguments() == null));
        api.logging().logToOutput("[ChatPanel] 工具参数是否为空字符串: " + (toolCall.getArguments() != null && toolCall.getArguments().trim().isEmpty()));
        api.logging().logToOutput("[ChatPanel] 工具参数长度: " + (toolCall.getArguments() != null ? toolCall.getArguments().length() : 0));
        
        appendToChat("系统", "正在调用工具: " + toolCall.getName(), false);
        debugLog("工具调用: " + toolCall.getName());
        debugLog("工具参数: " + (toolCall.getArguments() != null && !toolCall.getArguments().isEmpty() 
            ? toolCall.getArguments() 
            : "(空)"));
        
        // 如果参数为空，直接返回错误
        if (toolCall.getArguments() == null || toolCall.getArguments().trim().isEmpty()) {
            api.logging().logToOutput("[ChatPanel] 错误: 工具调用参数为空，无法执行");
            SwingUtilities.invokeLater(() -> {
                appendToChat("工具执行结果", "错误: 工具调用缺少参数。AI需要提供完整的工具参数才能执行。", false);
            });
            return;
        }
        
        api.logging().logToOutput("[ChatPanel] 开始执行工具，传递参数到ToolExecutor");
        // 执行工具（在后台线程中执行，避免阻塞UI）
        new Thread(() -> {
            long startTime = System.currentTimeMillis();
            api.logging().logToOutput("[ChatPanel] 工具执行线程已启动");
            String result = toolExecutor.executeTool(toolCall.getName(), toolCall.getArguments());
            long duration = System.currentTimeMillis() - startTime;
            
            api.logging().logToOutput("[ChatPanel] 工具执行完成，耗时: " + duration + "ms");
            api.logging().logToOutput("[ChatPanel] 工具执行结果: " + (result.length() > 500 ? result.substring(0, 500) + "..." : result));
            
            debugLog("工具执行完成，耗时: " + duration + "ms");
            debugLog("工具结果: " + (result.length() > 500 ? result.substring(0, 500) + "..." : result));
            
            // 显示工具执行结果
            SwingUtilities.invokeLater(() -> {
                appendToChat("工具执行结果", result, false);
                // 将工具结果保存，等待流式输出完成后处理
                pendingToolCalls.add(toolCall);
            });
        }).start();
    }
    */
    
    /* Tools call 相关代码已注释
    // 处理待处理的工具调用
    private void processPendingToolCalls(String userMessage) {
        if (pendingToolCalls.isEmpty()) return;
        
        StringBuilder toolResults = new StringBuilder();
        toolResults.append("\n\n工具调用结果：\n");
        
        for (AgentApiClient.ToolCall toolCall : pendingToolCalls) {
            String result = toolExecutor.executeTool(toolCall.getName(), toolCall.getArguments());
            toolResults.append("- ").append(toolCall.getName()).append(": ").append(result).append("\n");
        }
        
        // 清空待处理列表
        pendingToolCalls.clear();
        
        // 继续对话，将工具结果发送给AI
        // 这里可以触发新一轮的API调用，将工具结果包含在消息中
        appendToChat("系统", "工具执行完成，AI将基于结果继续回答", false);
    }
    
    // 处理工具结果并继续对话
    private void processToolResult(AgentApiClient.ToolCall toolCall, String result) {
        // 这里可以将工具结果发送回AI，让AI基于结果继续回答
        // 需要修改API调用逻辑以支持多轮对话
    }
    */
 

    // 内部聊天消息类（Serializable 以支持跨插件重载持久化）
    public static class ChatMessage implements Serializable {
        private static final long serialVersionUID = 1L;
        private String role;
        private String content;

        public ChatMessage(String role, String content) {
            this.role = role;
            this.content = content;
        }

        public String getRole() {
            return role;
        }

        public String getContent() {
            return content;
        }
    }
    
    // ========== 聊天历史持久化 ==========
    
    private static final String CHAT_HISTORY_FILENAME = ".burp_ai_chat_history.dat";
    /**
     * 历史文件反序列化白名单：项目目录可能被拷贝/共享，未过滤的 ObjectInputStream 等于任意对象反序列化。
     * 只允许列表 + ChatMessage + String，并限制深度/数量/字节。
     */
    static final java.io.ObjectInputFilter HISTORY_FILTER = java.io.ObjectInputFilter.Config.createFilter(
            "maxdepth=6;maxrefs=10000;maxbytes=67108864;maxarray=100000;"
                    + "java.util.ArrayList;java.util.LinkedList;java.util.Arrays$ArrayList;"
                    + "java.util.Collections$UnmodifiableRandomAccessList;java.util.Collections$UnmodifiableList;"
                    + "java.util.Collections$UnmodifiableCollection;java.util.ImmutableCollections$ListN;"
                    + "java.util.ImmutableCollections$List12;java.util.CollSer;"
                    + "com.ai.analyzer.ui.ChatPanel$ChatMessage;java.lang.String;java.lang.Object;!*");
    private static final int MAX_PERSISTED_MESSAGES = 50;
    private static final int MAX_MESSAGE_PERSIST_LENGTH = 8000;
    /** 测试可指向临时文件，避免把断言用的消息写进用户真实聊天历史 */
    private static final String CHAT_HISTORY_PATH_PROPERTY = "burp.ai.chatHistoryFile";
    /**
     * 侧栏回归测试（SharedChatHistoryCursorTest）用于验证“消息立即渲染”的标记文本。
     * 旧版本测试曾把它写进用户真实历史文件，插件启动后会当作历史回放。
     * 这里在加载/保存/渲染三处过滤，兼容已被污染的历史文件与运行中的内存历史。
     */
    private static final String TEST_HISTORY_MARKER = "这条消息必须立刻可见";

    private static boolean isTestHistoryArtifact(String content) {
        if (content == null) return false;
        String trimmed = content.trim();
        if (trimmed.isEmpty()) return false;
        // 允许同一标记重复多行（多点几次发送会形成多行气泡）
        return trimmed.lines().allMatch(line -> line.trim().equals(TEST_HISTORY_MARKER));
    }
    
    private File getChatHistoryFile() {
        // 路径在构造时固定：延迟保存的 Swing Timer 可能在测试清掉系统属性之后才触发，
        // 若此时再读属性会回落到真实 user.home，把测试消息写进用户历史。
        return chatHistoryFile;
    }

    private static File resolveChatHistoryFile() {
        String override = System.getProperty(CHAT_HISTORY_PATH_PROPERTY);
        if (override != null && !override.isBlank()) {
            return new File(override.trim());
        }
        return new File(System.getProperty("user.home"), CHAT_HISTORY_FILENAME);
    }

    /** 未绑定项目/默认项目的历史文件：构造时解析一次，之后不再受系统属性变化影响（尤其是延迟保存定时器）。 */
    private final File defaultChatHistoryFile = resolveChatHistoryFile();
    /** 当前项目的历史文件（随项目切换） */
    private volatile File chatHistoryFile = defaultChatHistoryFile;
    private final Object historyIoLock = new Object();

    private void saveChatHistory() {
        try {
            // 先取快照、后比对 epoch：bindProject 先递增 epoch 再清共享历史，
            // 所以 epoch 未变时拿到的快照一定是本项目的内容
            java.util.List<Object[]> snapshot = apiClient.getSharedChatUiHistorySnapshot();
            final File target;
            final com.ai.analyzer.project.ProjectContext owner;
            synchronized (historyIoLock) {
                if (apiClient.projectEpoch() != boundEpoch) return;
                target = getChatHistoryFile();
                owner = boundProject;
            }
            saveDirty = false;
            if (owner != null && owner.isClosed()) return; // 项目已删除：不在回收站里重建文件
            saveChatHistoryTo(target, snapshot);
        } catch (Exception e) {
            api.logging().logToError("[ChatPanel] 保存聊天历史失败: " + e.getMessage());
        }
    }

    private void saveChatHistoryTo(File target, java.util.List<Object[]> snapshot) {
        try {
            List<ChatMessage> toSave = new ArrayList<>();
            for (Object[] entry : snapshot) {
                String sender = (String) entry[0];
                String content = (String) entry[1];
                boolean isUser = (Boolean) entry[2];
                if (isTestHistoryArtifact(content)) {
                    continue;
                }
                if (content != null && content.length() > MAX_MESSAGE_PERSIST_LENGTH) {
                    content = content.substring(0, MAX_MESSAGE_PERSIST_LENGTH) + "\n...[已截断]";
                }
                toSave.add(new ChatMessage(isUser ? "user" : ("AI助手".equals(sender) ? "assistant" : "system"), content));
            }
            if (toSave.size() > MAX_PERSISTED_MESSAGES) {
                toSave = new ArrayList<>(toSave.subList(toSave.size() - MAX_PERSISTED_MESSAGES, toSave.size()));
            }
            File parent = target.getParentFile();
            if (parent != null && !parent.exists()) parent.mkdirs();
            // 先写临时文件再替换，崩溃时不留半截文件
            File tmp = new File(target.getPath() + ".tmp");
            try (ObjectOutputStream oos = new ObjectOutputStream(new FileOutputStream(tmp))) {
                oos.writeObject(toSave);
            }
            java.nio.file.Files.move(tmp.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Exception e) {
            api.logging().logToError("[ChatPanel] 保存聊天历史失败: " + e.getMessage());
        }
    }
    
    @SuppressWarnings("unchecked")
    private void loadChatHistory() {
        File historyFile = getChatHistoryFile();
        if (!historyFile.exists()) return;
        
        try (ObjectInputStream ois = new ObjectInputStream(new FileInputStream(historyFile))) {
            ois.setObjectInputFilter(HISTORY_FILTER);
            List<ChatMessage> loaded = (List<ChatMessage>) ois.readObject();
            if (loaded != null && !loaded.isEmpty()) {
                List<Object[]> entries = new ArrayList<>();
                for (ChatMessage msg : loaded) {
                    if (isTestHistoryArtifact(msg.getContent())) {
                        continue;
                    }
                    boolean isUser = "user".equals(msg.getRole());
                    String sender = isUser ? "你" : ("assistant".equals(msg.getRole()) ? "AI助手" : "系统");
                    entries.add(new Object[]{sender, msg.getContent(), isUser});
                }
                // 只写共享历史（并通知其它面板），渲染统一走 syncChatAreaFromSharedHistory
                apiClient.addChatUiEntriesIfEpoch(entries, boundEpoch);
                api.logging().logToOutput("[ChatPanel] 已恢复 " + loaded.size() + " 条聊天历史");
            }
        } catch (Exception e) {
            api.logging().logToError("[ChatPanel] 加载聊天历史失败（可能格式变更），已隔离: " + e.getMessage());
            com.ai.analyzer.project.JsonFiles.quarantine(historyFile.toPath());
        }
    }

    /**
     * 将 AI 回复以 Markdown 渲染追加到聊天区域（用于历史恢复和完整回复）。
     */
    private void appendMarkdownToChat(String sender, String markdownContent) {
        try {
            renderPreservingScroll(() -> {
                StyledDocument doc = chatArea.getStyledDocument();
                int start = doc.getLength();
                Style senderStyle = doc.addStyle("sender", null);
                StyleConstants.setBold(senderStyle, true);
                StyleConstants.setForeground(senderStyle, Color.GREEN);
                try {
                    doc.insertString(doc.getLength(), sender + ": \n", senderStyle);
                } catch (BadLocationException e) {
                    throw new RuntimeException(e);
                }

                MarkdownRenderer.appendMarkdown(chatArea, markdownContent);

                // 显式恢复左对齐，避免被用户气泡的 ALIGN_RIGHT 段落属性继承
                Style aiPara = doc.addStyle("aiMsgPara", null);
                StyleConstants.setAlignment(aiPara, StyleConstants.ALIGN_LEFT);
                doc.setParagraphAttributes(start, doc.getLength() - start, aiPara, true);

                Style spacing = doc.addStyle("spacing", null);
                try {
                    doc.insertString(doc.getLength(), "\n", spacing);
                } catch (BadLocationException e) {
                    throw new RuntimeException(e);
                }
            });
        } catch (Exception e) {
            appendToChat(sender, markdownContent, false);
        }
    }
    
    /**
     * 删除磁盘上的聊天历史文件。
     */
    private void deleteChatHistoryFile() {
        File historyFile = getChatHistoryFile();
        if (historyFile.exists()) {
            historyFile.delete();
        }
    }
}