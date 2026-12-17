package com.ai.analyzer.ui;

import burp.api.montoya.MontoyaApi;
import burp.api.montoya.http.message.HttpRequestResponse;
import com.ai.analyzer.core.AgentApiClient;
import com.ai.analyzer.ui.active.ChatTimeline;

import javax.swing.*;
import javax.swing.text.JTextComponent;
import java.awt.*;
import java.awt.event.KeyEvent;
import java.awt.event.KeyListener;
import java.io.*;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * Repeater 侧栏的 AI 助手：与主动模式共用 {@link ChatTimeline} 卡片式时间线
 * （用户卡 / 助手卡 / 内联工具行 / 思考行），不再是纯文本 JTextPane + 独立调试面板。
 *
 * <p>共享聊天历史（{@link AgentApiClient#addChatUiEntry}）、历史持久化、项目绑定、
 * 当前请求上下文与单飞约束保持原有语义。
 */
public class ChatPanel extends JPanel {
    private final MontoyaApi api;
    private final AgentApiClient apiClient;
    private AIAnalyzerTab analyzerTab; // 保存analyzerTab引用，用于获取API配置

    private ChatTimeline timeline;
    private JTextArea inputField;
    private JButton sendButton;
    private JButton clearContextButton;
    private JButton newSessionButton;
    private JButton stopButton;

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

    private int lastSyncedHistorySize = 0;
    /** 上次同步时共享历史的第 0 条；容量满后裁剪最旧条目靠它检测下标漂移 */
    private Object[] lastFirstHistoryEntry;
    private javax.swing.Timer saveDebouncerTimer;
    private final Runnable sharedHistoryListener;
    /** 模型行为订阅（add/remove 成对使用，避免覆盖其他订阅者） */
    private final java.util.function.Consumer<String> modelBehaviorConsumer =
            behavior -> {
                // ATTEMPT_START / RETRYING 是回滚检查点协议：同步在 EDT 上执行，保证
                // 检查点/回滚先于后续流式 chunk 生效。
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

    /** 当前正在流式输出的助手块（模型行为事件也落到它上面）；非流式时为 null */
    volatile ChatTimeline.AssistantBlock currentBlock;
    /** 进行中的思考增量缓冲（THINKING 为流式增量块，累积后整行重写） */
    private final StringBuilder currentThinking = new StringBuilder();
    private int attemptThinkingLen;
    /** 思考缓冲上限：推理模型一次可能输出数万字符，只保留尾部 */
    private static final int MAX_THINKING_CHARS = 8_000;

    public ChatPanel(MontoyaApi api, AgentApiClient apiClient) {
        this.api = api;
        this.apiClient = apiClient;

        initializeUI();

        bindToClientProject();
        // 同一项目 epoch 只有一个面板从磁盘加载历史，其余面板直接从共享历史渲染（避免重复加载）
        if (apiClient.claimSharedHistoryLoad(boundEpoch)) {
            loadChatHistory();
        }
        syncTimelineFromSharedHistory();

        sharedHistoryListener = () -> SwingUtilities.invokeLater(() -> {
            if (apiClient.projectEpoch() != boundEpoch) {
                reloadForProject();
            } else {
                syncTimelineFromSharedHistory();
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
        currentBlock = null;
        bindToClientProject();
        lastSyncedHistorySize = 0;
        lastFirstHistoryEntry = null;
        timeline.clear();
        if (apiClient.claimSharedHistoryLoad(boundEpoch)) {
            loadChatHistory();
        }
        syncTimelineFromSharedHistory();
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
        }
    }

    private void initializeUI() {
        setLayout(new BorderLayout());
        setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 6));

        // 顶部会话级操作（与主动模式一致的轻量工具行）
        JPanel topPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        newSessionButton = new JButton("＋ 新会话");
        newSessionButton.setToolTipText("新开一个会话：换新的会话 id 从头开始（当前聊天记录会清空；长期记忆保留）");
        newSessionButton.addActionListener(e -> newSession());
        UIStyles.styleSecondary(newSessionButton);

        clearContextButton = new JButton("清空上下文");
        clearContextButton.addActionListener(e -> clearContext());
        UIStyles.styleSecondary(clearContextButton);

        topPanel.add(newSessionButton);
        topPanel.add(clearContextButton);
        add(topPanel, BorderLayout.NORTH);

        // 会话时间线：卡片式（用户/助手/工具行），与主动分析面板一致
        timeline = new ChatTimeline();
        add(timeline, BorderLayout.CENTER);

        add(buildComposer(), BorderLayout.SOUTH);
    }

    /** 底部输入区：多行输入框 + 停止/发送。 */
    private JPanel buildComposer() {
        JPanel inputPanel = new JPanel(new BorderLayout(8, 4));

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

        inputField.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            private void adjustHeight() {
                SwingUtilities.invokeLater(() -> {
                    int lineCount = inputField.getLineCount();
                    int rows = Math.min(Math.max(lineCount, 2), 8);
                    int lineHeight = inputField.getFontMetrics(inputField.getFont()).getHeight();
                    inputScrollPane.setPreferredSize(new Dimension(0, rows * lineHeight + 8));
                    inputPanel.revalidate();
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
        return inputPanel;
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

    /** Burp Output 诊断日志：只写安全摘要（不含参数/思考/报文）。 */
    private void debugLog(String message) {
        api.logging().logToOutput("[AI助手-Debug] " + message);
    }

    /**
     * 模型行为流：TYPE|字段…（THINKING / TOOL_START|名|参数 / TOOL_END|名|failed|布尔 / TOOL_OUTPUT|名|输出）。
     * 全部渲染进当前助手块（工具行/思考行）；Burp Output 只记类型与长度。
     */
    private void handleModelBehavior(String message) {
        if (message == null || message.isEmpty()) return;
        String[] parts = message.split("\\|", -1);
        String type = parts[0];
        String detail = parts.length > 1 ? parts[1] : "";
        ChatTimeline.AssistantBlock block = currentBlock;
        switch (type) {
            case "ATTEMPT_START" -> {
                if (block != null) block.checkpointAttempt();
                attemptThinkingLen = currentThinking.length();
            }
            case "RETRYING" -> {
                if (block != null) block.rollbackAttempt();
                if (currentThinking.length() > attemptThinkingLen) {
                    currentThinking.setLength(Math.max(0, attemptThinkingLen));
                }
                if (detail != null && !detail.isEmpty()) {
                    if (block != null) block.addRetryNotice("连接中断，正在自动重试：" + detail);
                }
                debugLog("流式连接中断，自动重试: " + (detail == null ? 0 : detail.length()) + " 字符");
            }
            case "THINKING" -> {
                // 流式增量块：累积后整行重写（块内部截断到 160 字）
                if (detail != null && !detail.isEmpty()) {
                    currentThinking.append(detail);
                    if (currentThinking.length() > MAX_THINKING_CHARS) {
                        currentThinking.delete(0, currentThinking.length() - MAX_THINKING_CHARS);
                    }
                    if (block != null) block.setThinking(currentThinking.toString());
                }
            }
            case "TOOL_START" -> {
                flushThinking();
                String args = parts.length > 2 ? parts[2] : "";
                if (block != null) block.addTool(detail, args, true);
                debugLog("调用工具: " + detail
                        + (args.isBlank() ? "" : "（参数 " + args.length() + " 字符）"));
            }
            case "TOOL_END" -> {
                flushThinking();
                boolean failed = parts.length > 3 && Boolean.parseBoolean(parts[3]);
                if (block != null) block.addTool(detail, "", false, failed);
                debugLog((failed ? "工具失败: " : "工具完成: ") + detail);
            }
            case "TOOL_OUTPUT" -> {
                String output = parts.length > 2 ? parts[2] : "";
                if (block != null) block.addToolOutput(detail, output);
            }
            default -> {
                flushThinking();
                debugLog("事件 " + type + "（" + (detail == null ? 0 : detail.length()) + " 字符）");
            }
        }
    }

    /** 思考段落结束：只把长度写进 Burp Output（思考内容可能复述报文/凭据），重置缓冲。 */
    private void flushThinking() {
        if (currentThinking.length() > 0) {
            debugLog("思考 " + currentThinking.length() + " 字符");
        }
        currentThinking.setLength(0);
    }

    private void sendMessage() {
        if (isStreaming) return;

        // 侧栏与主动分析共用 AgentApiClient，并发会互相覆盖 consumer。
        // 客户端已做单飞拦截，这里先给出干净提示，避免用户先发出消息再报错。
        if (apiClient != null && apiClient.isAnalysisInFlight()) {
            timeline.addSystem(AgentApiClient.CONCURRENT_ANALYSIS_MESSAGE);
            return;
        }

        String message = inputField.getText().trim();

        // 如果没有用户输入，使用默认分析提示
        String finalMessage = message.isEmpty() ? "请分析当前请求的安全风险" : message;

        if (message.isEmpty()) {
            // 让"空输入 → 默认提示词"这个隐含行为可见，而不是静默发生
            timeline.addSystem("输入为空，已使用默认提示词: " + finalMessage);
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
        if (shouldSendRequestPayload) {
            int totalLength = 0;
            if (currentRequest.request() != null) {
                totalLength += currentRequest.request().toByteArray().getBytes().length;
            }
            if (currentRequest.response() != null) {
                totalLength += currentRequest.response().toByteArray().getBytes().length;
            }
            if (totalLength > com.ai.analyzer.util.HttpFormatter.DEFAULT_MAX_LENGTH) {
                timeline.addSystem("HTTP内容过长（" + totalLength + " 字符），完整报文将缓存，提示词仅含预览与 fileId");
            }
        }

        // 助手卡片：chunk 与工具/思考事件都渲染到这一块
        ChatTimeline.AssistantBlock block = timeline.startAssistant("AI助手");
        timeline.finishAssistant(); // 由本面板持有块，时间线不再自动追加
        currentBlock = block;
        currentThinking.setLength(0);

        final long runEpoch = boundEpoch;
        currentWorker = new SwingWorker<Void, String>() {
            @Override
            protected Void doInBackground() {
                try {
                    // 构建上下文
                    StringBuilder contextBuilder = new StringBuilder();
                    if (currentRequest != null) {
                        contextBuilder.append("当前请求信息：\n");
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
                        contextBuilder.append("【当前模式：自由对话】\n");
                        contextBuilder.append("当前没有关联的HTTP请求。你可以：\n");
                        contextBuilder.append("1. 使用 get_proxy_http_history 获取最近的代理历史，分析其中的请求\n");
                        contextBuilder.append("2. 使用 get_proxy_http_history_regex 按关键词搜索特定请求\n");
                        contextBuilder.append("3. 直接咨询安全测试相关问题\n");
                        contextBuilder.append("4. 请求我帮你构造特定的测试 payload\n\n");
                    }
                    contextBuilder.append("用户问题：").append(finalMessage);

                    updateApiConfig();

                    debugLog("开始调用AI API");
                    debugLog("用户消息长度: " + finalMessage.length() + " 字符");
                    debugLog("API URL: " + apiClient.getApiUrl());
                    debugLog("API Key: " + (apiClient.getApiKey().isEmpty() ? "未设置" : "已设置"));
                    debugLog("上下文长度: " + contextBuilder.length() + " 字符");

                    apiClient.setSystemNoticeConsumer(systemNotice ->
                            SwingUtilities.invokeLater(() -> {
                                if (runId == streamRunId) timeline.addSystem(systemNotice);
                            }));
                    apiClient.addModelBehaviorConsumer(modelBehaviorConsumer);

                    java.util.function.Consumer<String> chunkHandler = chunk -> {
                        if (isCancelled() || !isStreaming || runId != streamRunId) return;
                        block.append(chunk);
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

                    debugLog("AI API调用完成，回复长度: " + block.text().length());
                } catch (Exception e) {
                    if (isCancelled() || runId != streamRunId) return null;
                    SwingUtilities.invokeLater(() -> {
                        if (runId == streamRunId) timeline.addSystem("分析错误: " + e.getMessage());
                    });
                }
                return null;
            }

            @Override
            protected void done() {
                try {
                    get();
                    // 迟到的 done（切过项目/会话）不得写进新项目的历史
                    if (runId != streamRunId || runEpoch != apiClient.projectEpoch()) return;
                    if (!isCancelled()) {
                        addToSharedHistory("AI助手", block.text(), false);
                        // 流式内容已经直接渲染进时间线了。addToSharedHistory 故意不推进游标
                        // （否则普通消息在 listener 触发的 sync 里会被跳过），所以这里必须显式补上，
                        // 否则 addChatUiEntry 触发的 sharedHistoryListener 会把同一条回复再渲染一遍。
                        lastSyncedHistorySize = apiClient.getSharedChatUiHistorySize();
                        lastFirstHistoryEntry = lastSyncedHistorySize > 0
                                ? apiClient.getSharedChatUiHistoryEntry(0) : null;
                        debouncedSave();
                    }
                } catch (Exception e) {
                    if (!isCancelled() && runId == streamRunId) {
                        timeline.addSystem("分析错误: " + e.getMessage());
                    }
                } finally {
                    if (runId == streamRunId) {
                        isStreaming = false;
                    }
                    // 结束块（stopStreaming/清空只置空引用，收尾统一由这里做一次，
                    // 避免 finish() 二次渲染已渲染过的 Markdown）
                    block.finish();
                    if (runId == streamRunId) {
                        currentBlock = null;
                        sendButton.setEnabled(true);
                        stopButton.setEnabled(false);
                    }
                }
            }
        };

        currentWorker.execute();
    }

    private void stopStreaming() {
        if (currentWorker != null && !currentWorker.isDone()) {
            if (apiClient != null) {
                apiClient.cancelStreaming();
            }
            streamRunId++;
            currentWorker.cancel(true);
            isStreaming = false;
            sendButton.setEnabled(true);
            stopButton.setEnabled(false);
            flushThinking();
            // 块的收尾交给 worker 的 done()（那里统一 finish 一次）
            currentBlock = null;
            appendToChatAndShare("系统", "[输出已中断]", false);
        }
    }

    /** 历史/系统消息渲染入口（保留原名，测试与同步逻辑共用）。 */
    private void appendToChat(String sender, String message, boolean isUser) {
        if (message == null) return;
        if (isUser) {
            timeline.addUser(message, null);
        } else if (sender != null && sender.contains("系统")) {
            timeline.addSystem(message);
        } else {
            ChatTimeline.AssistantBlock block = timeline.startAssistant(sender == null ? "AI助手" : sender);
            timeline.finishAssistant();
            block.append(message);
            block.finish();
        }
    }

    private void appendToChatAndShare(String sender, String message, boolean isUser) {
        // 先入共享历史，再统一由 sync 渲染，避免手动渲染与异步 listener 重复/竞态（插件重载后首次发送曾被误清空）
        addToSharedHistory(sender, message, isUser);
        syncTimelineFromSharedHistory();
        debouncedSave();
    }

    private void addToSharedHistory(String sender, String content, boolean isUser) {
        apiClient.addChatUiEntry(sender, content, isUser);
        // 注意：这里**不能**推进 lastSyncedHistorySize。
        // 它是「已渲染到哪一条」的游标，由 syncTimelineFromSharedHistory() 在渲染后自行推进。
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

    private void syncTimelineFromSharedHistory() {
        int currentSize = apiClient.getSharedChatUiHistorySize();

        // 共享历史上限 MAX_SHARED_UI_HISTORY，超出后 addChatUiEntry 会裁掉最旧条目，
        // 此时下标发生偏移，游标会比列表更长。若不处理，currentSize <= lastSyncedHistorySize
        // 会永久成立，后续消息再也不渲染。容量满后长度恒为 200，不能只比较长度，
        // 还要比较第 0 条是否变化，变了就整体重建一次。
        Object[] firstEntry = currentSize > 0 ? apiClient.getSharedChatUiHistoryEntry(0) : null;
        boolean shifted = lastFirstHistoryEntry != null
                && !java.util.Objects.deepEquals(firstEntry, lastFirstHistoryEntry);
        if (currentSize < lastSyncedHistorySize || shifted) {
            lastSyncedHistorySize = 0;
            timeline.clear();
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
            appendToChat(sender, content, isUser);
        }
        lastSyncedHistorySize = currentSize;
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
        if (currentWorker != null && !currentWorker.isDone()) {
            streamRunId++;
            currentWorker.cancel(true);
            isStreaming = false;
            sendButton.setEnabled(true);
            stopButton.setEnabled(false);
            // 块的收尾交给 worker 的 done()
            currentBlock = null;
        }

        apiClient.clearSharedChatUiHistory();
        lastSyncedHistorySize = 0;
        lastFirstHistoryEntry = null;
        flushThinking();
        timeline.clear();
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
            // 块的收尾交给 worker 的 done()
            currentBlock = null;
        }
        apiClient.startNewSession();
        apiClient.clearSharedChatUiHistory();
        lastSyncedHistorySize = 0;
        lastFirstHistoryEntry = null;
        flushThinking();
        timeline.clear();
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
                // 只写共享历史（并通知其它面板），渲染统一走 syncTimelineFromSharedHistory
                apiClient.addChatUiEntriesIfEpoch(entries, boundEpoch);
                api.logging().logToOutput("[ChatPanel] 已恢复 " + loaded.size() + " 条聊天历史");
            }
        } catch (Exception e) {
            api.logging().logToError("[ChatPanel] 加载聊天历史失败（可能格式变更），已隔离: " + e.getMessage());
            com.ai.analyzer.project.JsonFiles.quarantine(historyFile.toPath());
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
