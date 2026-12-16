package com.ai.analyzer.ui.active;

import burp.api.montoya.MontoyaApi;
import com.ai.analyzer.agent.organizer.OrganizerCoordinator;
import com.ai.analyzer.core.AgentApiClient;
import com.ai.analyzer.core.AgentRole;
import com.ai.analyzer.core.SessionStore;
import com.ai.analyzer.project.ProjectContext;
import com.ai.analyzer.ui.UIStyles;
import com.ai.analyzer.util.AppLogBuffer;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 主动分析的多会话工作区（Claude Code desktop 风格）。
 *
 * <p>左侧是可折叠的会话栏，右侧是 {@link CardLayout}：每个打开的会话拥有自己的
 * {@link ActiveAnalysisPanel}、ACTIVE 客户端、ORGANIZER 客户端与 {@link OrganizerCoordinator}，
 * 因此多个会话可以并行运行（后台会话的 Loop/整理继续跑），切换只是切换查看对象。
 *
 * <p>会话数据本身由项目的 {@link SessionStore} 持久化；未打开的会话点开时按 sid 新建客户端
 * （AgentScope 状态按 sid 保存，上下文可续）。为限制资源占用，同时打开的会话数有上限，
 * 超出的非运行中会话会被关闭（记录仍在列表里，可随时再点开）。
 */
public class ActiveSessionWorkspace extends JPanel {

    /** 宿主（AIAnalyzerTab）需要提供的回调。 */
    public interface Host {
        /** 运行前把设置页当前 UI 配置推给该会话的两个客户端。 */
        void applyConfigToSession(AgentApiClient active, AgentApiClient organizer);

        boolean isAutoContinueEnabled();

        void setAutoContinueEnabled(boolean enabled);

        int maxRounds();

        /** Loop 续跑前确保界面处于主动模式（仅对当前选中的会话调用）。 */
        void ensureActiveModeVisible();

        /** 选中的会话面板变化（AIAnalyzerTab 同步 activeAnalysisPanel 字段/提示词接线）。 */
        void onSelectedPanelChanged(ActiveAnalysisPanel panel);

        /** 选中会话的分析状态变化（底部「开始分析/停止」按钮）。 */
        void onSelectedAnalysisStateChanged(boolean analyzing);
    }

    private static final int MAX_OPEN_SESSIONS = 8;
    private static final int SIDEBAR_WIDTH = 230;
    private static final int COLLAPSED_WIDTH = 28;
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");

    private final MontoyaApi api;
    private final PassiveDataSource dataSource;
    private final Host host;

    private ProjectContext project;
    /** 会话运行时表：EDT 增删、后台线程（配置扇出/预热）遍历，需同步包装。 */
    private final Map<String, SessionRuntime> open =
            java.util.Collections.synchronizedMap(new LinkedHashMap<>());
    private String selectedSid;

    private final CardLayout cards = new CardLayout();
    private final JPanel cardPanel = new JPanel(cards);
    private final DefaultListModel<SessionStore.Session> listModel = new DefaultListModel<>();
    private final JList<SessionStore.Session> sessionList = new JList<>(listModel);
    private JPanel sidebarPanel;
    private JPanel sidebarHost;
    private JPanel collapsedStrip;
    private boolean updatingList;

    /** 一个打开会话的完整运行时。 */
    private static final class SessionRuntime {
        final String sid;
        final AgentApiClient active;
        final AgentApiClient organizer;
        final ActiveAnalysisPanel panel;
        OrganizerCoordinator coordinator;

        SessionRuntime(String sid, AgentApiClient active, AgentApiClient organizer, ActiveAnalysisPanel panel) {
            this.sid = sid;
            this.active = active;
            this.organizer = organizer;
            this.panel = panel;
        }

        boolean isRunning() {
            return panel.isAnalyzing() || (coordinator != null && coordinator.isRunning());
        }
    }

    public ActiveSessionWorkspace(MontoyaApi api, PassiveDataSource dataSource, Host host) {
        this.api = api;
        this.dataSource = dataSource;
        this.host = host;
        setLayout(new BorderLayout(0, 0));
        buildUi();
    }

    // ================= UI =================

    private void buildUi() {
        sidebarPanel = buildSidebar();
        collapsedStrip = buildCollapsedStrip();
        collapsedStrip.setVisible(false);

        sidebarHost = new JPanel(new BorderLayout());
        sidebarHost.add(sidebarPanel, BorderLayout.CENTER);
        sidebarHost.add(collapsedStrip, BorderLayout.EAST);
        sidebarHost.setPreferredSize(new Dimension(SIDEBAR_WIDTH + COLLAPSED_WIDTH, Integer.MAX_VALUE));
        add(sidebarHost, BorderLayout.WEST);
        add(cardPanel, BorderLayout.CENTER);
    }

    private JPanel buildSidebar() {
        JPanel side = new JPanel(new BorderLayout(0, 4));
        side.setBorder(new EmptyBorder(2, 2, 2, 4));
        side.setPreferredSize(new Dimension(SIDEBAR_WIDTH, 0));

        JPanel head = new JPanel(new BorderLayout(4, 0));
        JLabel title = new JLabel("会话");
        UIStyles.setFont(title, 12f, Font.BOLD);
        head.add(title, BorderLayout.WEST);

        JPanel collapseWrap = new JPanel(new FlowLayout(FlowLayout.RIGHT, 2, 0));
        JButton collapse = new JButton("收起");
        collapse.setToolTipText("收起会话栏（后台会话继续运行）");
        UIStyles.styleSecondary(collapse);
        collapse.setMargin(new Insets(0, 4, 0, 4));
        collapse.setFocusable(false);
        collapse.addActionListener(e -> setSidebarCollapsed(true));
        collapseWrap.add(collapse);
        head.add(collapseWrap, BorderLayout.EAST);
        side.add(head, BorderLayout.NORTH);

        sessionList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        sessionList.setFixedCellHeight(46);
        sessionList.setToolTipText("双击重命名会话；右键更多操作");
        sessionList.setCellRenderer(new SessionCellRenderer());
        sessionList.addListSelectionListener(e -> {
            if (updatingList || e.getValueIsAdjusting()) return;
            SessionStore.Session s = sessionList.getSelectedValue();
            if (s != null && !s.id().equals(selectedSid)) {
                selectSession(s.id());
            }
        });
        sessionList.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                if (e.getClickCount() == 2 && SwingUtilities.isLeftMouseButton(e)) {
                    renameSessionAt(sessionList.locationToIndex(e.getPoint()));
                }
            }

            @Override
            public void mousePressed(MouseEvent e) {
                showRowMenu(e);
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                showRowMenu(e);
            }

            private void showRowMenu(MouseEvent e) {
                if (!e.isPopupTrigger()) return;
                int index = sessionList.locationToIndex(e.getPoint());
                if (index < 0) return;
                sessionList.setSelectedIndex(index);
                JPopupMenu menu = new JPopupMenu();
                JMenuItem rename = new JMenuItem("重命名…");
                rename.addActionListener(a -> renameSessionAt(index));
                menu.add(rename);
                JMenuItem remove = new JMenuItem("删除会话…");
                remove.addActionListener(a -> deleteSelectedSession());
                menu.add(remove);
                menu.show(sessionList, e.getX(), e.getY());
            }
        });
        JScrollPane listScroll = new JScrollPane(sessionList);
        listScroll.setBorder(UIStyles.scrollBorder());
        side.add(listScroll, BorderLayout.CENTER);

        JPanel actions = new JPanel(new GridLayout(1, 2, 4, 0));
        JButton newSession = new JButton("＋ 新会话");
        newSession.setToolTipText("新建一个可并行运行的会话（原会话保留，可随时切回）");
        UIStyles.styleSecondary(newSession);
        newSession.addActionListener(e -> newSession());
        JButton deleteSession = new JButton("删除");
        deleteSession.setToolTipText("删除选中的会话及其 Agent 上下文（不可恢复）");
        UIStyles.styleSecondary(deleteSession);
        deleteSession.addActionListener(e -> deleteSelectedSession());
        actions.add(newSession);
        actions.add(deleteSession);
        side.add(actions, BorderLayout.SOUTH);
        return side;
    }

    private JPanel buildCollapsedStrip() {
        JPanel strip = new JPanel(new BorderLayout());
        strip.setPreferredSize(new Dimension(28, 0));
        JPanel chars = new JPanel();
        chars.setLayout(new BoxLayout(chars, BoxLayout.Y_AXIS));
        chars.setOpaque(false);
        for (String ch : new String[]{"会", "话", ">"}) {
            JLabel l = new JLabel(ch);
            l.setAlignmentX(CENTER_ALIGNMENT);
            chars.add(l);
        }
        JButton expand = new JButton();
        expand.setLayout(new BorderLayout());
        expand.add(chars, BorderLayout.CENTER);
        expand.setToolTipText("展开会话栏");
        expand.setMargin(new Insets(2, 0, 2, 0));
        expand.setFocusable(false);
        UIStyles.styleSecondary(expand);
        expand.addActionListener(e -> setSidebarCollapsed(false));
        strip.add(expand, BorderLayout.NORTH);
        return strip;
    }

    private void setSidebarCollapsed(boolean collapsed) {
        sidebarPanel.setVisible(!collapsed);
        collapsedStrip.setVisible(collapsed);
        // 宿主宽度必须跟着变，否则隐藏后仍占着 230px 空白，右侧不会变大
        sidebarHost.setPreferredSize(new Dimension(
                collapsed ? COLLAPSED_WIDTH : SIDEBAR_WIDTH + COLLAPSED_WIDTH, Integer.MAX_VALUE));
        revalidate();
        repaint();
    }

    // ================= 项目 / 会话装载 =================

    /** 项目切换/首次绑定后重建会话列表（EDT）。 */
    public void reloadForCurrentProject(ProjectContext ctx) {
        this.project = ctx;
        stopAndDisposeAll();
        open.clear();
        cardPanel.removeAll();
        selectedSid = null;
        refreshSessionList();
        if (ctx == null) {
            return;
        }
        // 上次使用的会话：项目状态里记录的 ACTIVE sid；不在列表里则用最新会话；都没有则新建
        String last = ctx.lastSessionId(AgentRole.ACTIVE);
        String pick = null;
        for (int i = 0; i < listModel.size(); i++) {
            if (last != null && last.equals(listModel.getElementAt(i).id())) {
                pick = last;
                break;
            }
        }
        if (pick == null && last != null && !last.isBlank()) {
            // 项目状态里记录了上次会话但还没有 UI 轮次记录：仍然打开它（首轮后自动建档）
            pick = last;
        }
        if (pick == null && listModel.size() > 0) {
            pick = listModel.getElementAt(0).id();
        }
        if (pick == null) {
            newSession();
        } else {
            selectSession(pick);
        }
    }

    /** 重建左侧列表（EDT；合并 SessionStore 与会话状态）。 */
    public void refreshSessionList() {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(this::refreshSessionList);
            return;
        }
        List<SessionStore.Session> sessions = project == null
                ? new ArrayList<>() : project.sessions().list();
        updatingList = true;
        try {
            listModel.clear();
            for (SessionStore.Session s : sessions) {
                listModel.addElement(s);
            }
            if (selectedSid != null) {
                for (int i = 0; i < listModel.size(); i++) {
                    if (selectedSid.equals(listModel.getElementAt(i).id())) {
                        sessionList.setSelectedIndex(i);
                        break;
                    }
                }
            }
        } finally {
            updatingList = false;
        }
        sessionList.repaint();
    }

    /** 新建会话并选中（EDT）。 */
    public void newSession() {
        if (project == null) return;
        String title = "自由对话 " + LocalTime.now().format(TIME_FMT);
        AgentApiClient active = new AgentApiClient(api, "", "", AgentRole.ACTIVE);
        active.bindProjectKeepingSession(project);
        String sid = active.getCurrentSessionId();
        if (project.sessions().detail(sid) == null) {
            project.sessions().createSession(sid, title);
        }
        SessionRuntime rt = createRuntime(sid, active, null);
        addRuntime(rt);
        selectSession(sid);
        AppLogBuffer.info("ActiveSessionWorkspace", "新建会话 " + abbreviate(sid) + "（并行会话数 " + open.size() + "）");
    }

    /** 选中会话（必要时打开）。 */
    public void selectSession(String sid) {
        if (sid == null || project == null) return;
        SessionRuntime rt = open.get(sid);
        if (rt == null) {
            AgentApiClient active = new AgentApiClient(api, "", "", AgentRole.ACTIVE);
            active.bindProjectAt(project, sid);
            if (project.sessions().detail(sid) == null) {
                project.sessions().createSession(sid, "会话 " + LocalTime.now().format(TIME_FMT));
            }
            rt = createRuntime(sid, active, null);
            selectedSid = sid;
            addRuntime(rt);
        }
        selectedSid = sid;
        cards.show(cardPanel, sid);
        updatingList = true;
        try {
            for (int i = 0; i < listModel.size(); i++) {
                if (sid.equals(listModel.getElementAt(i).id())) {
                    sessionList.setSelectedIndex(i);
                    break;
                }
            }
        } finally {
            updatingList = false;
        }
        if (host != null) {
            host.onSelectedPanelChanged(rt.panel);
            host.onSelectedAnalysisStateChanged(rt.panel.isAnalyzing());
        }
        AppLogBuffer.info("ActiveSessionWorkspace", "切到会话 " + abbreviate(sid)
                + (rt.isRunning() ? "（运行中）" : ""));
    }

    /** 手动重命名（双击或右键菜单）：定型后自动标题不再覆盖。 */
    private void renameSessionAt(int index) {
        if (index < 0 || index >= listModel.size()) return;
        SessionStore.Session s = listModel.getElementAt(index);
        String title = (String) JOptionPane.showInputDialog(this, "会话标题：", "重命名会话",
                JOptionPane.PLAIN_MESSAGE, null, null, s.title());
        if (title == null || title.isBlank()) return;
        if (project != null) {
            project.sessions().renameSession(s.id(), title.trim());
        }
        refreshSessionList();
    }

    /** 首轮完成后用一次轻量模型调用生成会话标题（已定型则跳过，失败静默）。 */
    private void maybeAutoTitle(SessionRuntime rt, AgentApiClient.CompletedRun run) {
        final ProjectContext ctx = run.project() != null ? run.project() : project;
        if (ctx == null || ctx.sessions().isClosed()) return;
        Thread t = new Thread(() -> {
            try {
                SessionStore.SessionDetail d = ctx.sessions().detail(rt.sid);
                // 已定型，或前几轮都没生成成功（避免 Loop 每轮重复请求模型）
                if (d == null || d.session().titleLocked() || d.session().turnCount() > 2) return;
                String title = com.ai.analyzer.core.SessionTitleGenerator.generate(
                        rt.active.getConfig(), run.userPrompt(), run.response());
                if (title == null) return;
                ctx.sessions().autoTitleSession(rt.sid, title);
                SwingUtilities.invokeLater(this::refreshSessionList);
                AppLogBuffer.info("ActiveSessionWorkspace", "会话 " + abbreviate(rt.sid) + " 自动标题: " + title);
            } catch (Exception e) {
                AppLogBuffer.info("ActiveSessionWorkspace", "自动标题失败: " + e.getMessage());
            }
        }, "session-auto-title");
        t.setDaemon(true);
        t.start();
    }

    public void deleteSelectedSession() {
        String sid = selectedSid;
        if (sid == null) return;
        int r = JOptionPane.showConfirmDialog(this,
                "确定删除该会话及其 Agent 上下文吗？此操作不可恢复。", "删除会话", JOptionPane.YES_NO_OPTION);
        if (r != JOptionPane.YES_OPTION) return;
        SessionRuntime rt = open.get(sid);
        if (rt != null) {
            if (rt.isRunning()) {
                int r2 = JOptionPane.showConfirmDialog(this,
                        "该会话正在运行，删除会立即停止它。继续？", "删除运行中的会话", JOptionPane.YES_NO_OPTION);
                if (r2 != JOptionPane.YES_OPTION) return;
            }
            stopRuntime(rt);
            disposeRuntime(rt);
        }
        selectedSid = null;
        final ProjectContext ctx = project;
        if (project != null) {
            project.sessions().deleteSession(sid);
        }
        refreshSessionList();
        // 先选下一个会话（会把 lastSessionId 写成新会话），再后台清理被删会话的 AgentScope 状态。
        // 状态目录按项目隔离：用一个临时客户端在该项目下删除 (user.name, sid)，
        // 不能沿用已解绑的会话客户端（解绑后会把删除指向默认状态库）。
        if (listModel.size() > 0) {
            selectSession(listModel.getElementAt(0).id());
        } else {
            newSession();
        }
        final String nextLast = ctx == null ? null : ctx.lastSessionId(AgentRole.ACTIVE);
        Thread t = new Thread(() -> {
            AgentApiClient cleaner = new AgentApiClient(api, "", "", AgentRole.ACTIVE);
            try {
                cleaner.bindProjectAt(ctx, sid);
                cleaner.deleteSessionState(sid);
            } catch (Exception e) {
                AppLogBuffer.info("ActiveSessionWorkspace", "删除会话状态失败: " + e.getMessage());
            } finally {
                try { cleaner.bindProject(null); } catch (Exception ignored) { }
                try { cleaner.shutdownForUnload(); } catch (Exception ignored) { }
                // cleaner 的 bindProjectAt 会把这一个已删 sid 写成 lastSessionId，恢复成新选中会话
                if (ctx != null && nextLast != null && sid.equals(ctx.lastSessionId(AgentRole.ACTIVE))) {
                    ctx.setLastSessionId(AgentRole.ACTIVE, nextLast);
                }
            }
        }, "delete-session-state");
        t.setDaemon(true);
        t.start();
        AppLogBuffer.info("ActiveSessionWorkspace", "已删除会话 " + abbreviate(sid));
    }

    // ================= 运行时构建 =================

    private SessionRuntime createRuntime(String sid, AgentApiClient active, AgentApiClient organizerOrNull) {
        AgentApiClient organizer = organizerOrNull;
        if (organizer == null) {
            organizer = new AgentApiClient(api, "", "", AgentRole.ORGANIZER);
            organizer.bindProject(project);
        }
        if (host != null) {
            host.applyConfigToSession(active, organizer);
        }
        ActiveAnalysisPanel panel = new ActiveAnalysisPanel(api);
        SessionRuntime rt = new SessionRuntime(sid, active, organizer, panel);

        // 整理线程的 ThreadLocal 到不了 EDT：投递前先在本线程取出本轮交接随 runnable 一起带过去，
        // 否则面板在 EDT 上读 currentRoundRun() 恒为 null，过期轮次过滤与 lastOrganizerTag 都会失效。
        OrganizerCoordinator coordinator = new OrganizerCoordinator(
                organizer,
                instruction -> {
                    var run = OrganizerCoordinator.currentRoundRun();
                    SwingUtilities.invokeLater(() -> {
                        rt.panel.noteOrganizerRun(run);
                        handleContinue(rt, instruction);
                    });
                },
                report -> {
                    var run = OrganizerCoordinator.currentRoundRun();
                    SwingUtilities.invokeLater(() -> {
                        rt.panel.noteOrganizerRun(run);
                        rt.panel.showOrganizerReport(report.markdown(), report.file());
                    });
                },
                phase -> {
                    var run = OrganizerCoordinator.currentRoundRun();
                    SwingUtilities.invokeLater(() -> {
                        rt.panel.noteOrganizerRun(run);
                        rt.panel.setOrganizerPhase(phase);
                    });
                },
                event -> {
                    var run = OrganizerCoordinator.currentRoundRun();
                    SwingUtilities.invokeLater(() -> {
                        rt.panel.noteOrganizerRun(run);
                        rt.panel.appendOrganizerEvent(event);
                    });
                },
                host::isAutoContinueEnabled,
                host::maxRounds);
        rt.coordinator = coordinator;
        coordinator.setActiveClient(active);

        panel.bind(active,
                () -> host.applyConfigToSession(rt.active, rt.organizer),
                analyzing -> handleState(rt, analyzing),
                dataSource);
        panel.setOnRunStarted(coordinator::resetLoop);
        panel.setOnRunCompleted(run -> {
            coordinator.onActiveRunCompleted(run);
            refreshSessionList();
            maybeAutoTitle(rt, run);
        });
        panel.bindAutoContinue(host::isAutoContinueEnabled, host::setAutoContinueEnabled);
        panel.bindStopLoop(() -> stopRuntime(rt));
        // 新面板的 Loop 勾选框跟随当前设置（applySettings 只同步当时已打开的面板）
        panel.syncLoopCheckbox(host.isAutoContinueEnabled());
        return rt;
    }

    private void addRuntime(SessionRuntime rt) {
        open.put(rt.sid, rt);
        cardPanel.add(rt.panel, rt.sid);
        evictIfNeeded();
    }

    /** 同时打开的会话过多时，关闭最久未查看且未运行的会话（记录仍在列表里）。 */
    private void evictIfNeeded() {
        while (open.size() > MAX_OPEN_SESSIONS) {
            SessionRuntime victim = null;
            for (SessionRuntime rt : new ArrayList<>(open.values())) {
                if (!rt.sid.equals(selectedSid) && !rt.isRunning()) {
                    victim = rt;
                    break;
                }
            }
            if (victim == null) return;
            AppLogBuffer.info("ActiveSessionWorkspace", "打开会话数超过上限，关闭空闲会话 " + abbreviate(victim.sid));
            disposeRuntime(victim);
        }
    }

    private void handleContinue(SessionRuntime rt, String instruction) {
        if (rt.coordinator.isStopped()) {
            rt.panel.setOrganizerPhase("已停止");
            return;
        }
        if (rt.sid.equals(selectedSid) && host != null) {
            host.ensureActiveModeVisible();
        }
        if (!rt.panel.continueWithInstruction(instruction)) {
            rt.coordinator.stop();
            rt.panel.setOrganizerPhase("已停止：主动分析未启动");
            AppLogBuffer.info("ActiveSessionWorkspace",
                    "会话 " + abbreviate(rt.sid) + " 整理已判继续，但主动分析未能启动；循环已停止");
        }
    }

    private void handleState(SessionRuntime rt, boolean analyzing) {
        Runnable task = () -> {
            sessionList.repaint();
            if (rt.sid.equals(selectedSid) && host != null) {
                host.onSelectedAnalysisStateChanged(analyzing);
            }
            if (!analyzing) {
                // 轮次写入 SessionStore 在后台线程，稍后再刷一次列表（标题/轮数）
                javax.swing.Timer t = new javax.swing.Timer(800, e -> {
                    ((javax.swing.Timer) e.getSource()).stop();
                    refreshSessionList();
                });
                t.setRepeats(false);
                t.start();
            }
        };
        if (SwingUtilities.isEventDispatchThread()) task.run();
        else SwingUtilities.invokeLater(task);
    }

    // ================= 停止 / 释放 =================

    public void stopSelected() {
        SessionRuntime rt = selectedSid == null ? null : open.get(selectedSid);
        if (rt != null) stopRuntime(rt);
    }

    /** 「清空结果」：停止选中会话的整理链并清空其时间线。 */
    public void clearSelected() {
        SessionRuntime rt = selectedSid == null ? null : open.get(selectedSid);
        if (rt == null) return;
        try { rt.coordinator.stop(); } catch (Exception ignored) { }
        rt.panel.clearResults();
    }

    public void stopAll() {
        for (SessionRuntime rt : new ArrayList<>(open.values())) {
            stopRuntime(rt);
        }
    }

    private void stopRuntime(SessionRuntime rt) {
        try { rt.coordinator.stop(); } catch (Exception ignored) { }
        try { rt.organizer.cancelStreaming(); } catch (Exception ignored) { }
        try { rt.active.cancelStreaming(); } catch (Exception ignored) { }
        try { rt.panel.stopAnalysis(); } catch (Exception ignored) { }
    }

    /** 关闭一个会话的界面与客户端（保留 SessionStore 记录）。 */
    private void disposeRuntime(SessionRuntime rt) {
        stopRuntime(rt);
        open.remove(rt.sid);
        cardPanel.remove(rt.panel);
        try { rt.active.bindProject(null); } catch (Exception ignored) { }
        try { rt.organizer.bindProject(null); } catch (Exception ignored) { }
        try { rt.active.shutdownForUnload(); } catch (Exception ignored) { }
        try { rt.organizer.shutdownForUnload(); } catch (Exception ignored) { }
        cardPanel.revalidate();
        cardPanel.repaint();
    }

    private void stopAndDisposeAll() {
        for (SessionRuntime rt : new ArrayList<>(open.values())) {
            disposeRuntime(rt);
        }
    }

    /** 限时等待所有会话的主动/整理轮收尾（项目切换前）。 */
    public boolean awaitIdle(long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(0, timeoutMs);
        boolean ok = true;
        for (SessionRuntime rt : new ArrayList<>(open.values())) {
            ok &= rt.coordinator.awaitIdle(Math.max(0, deadline - System.currentTimeMillis()));
        }
        while (System.currentTimeMillis() < deadline) {
            boolean busy = false;
            for (SessionRuntime rt : new ArrayList<>(open.values())) {
                if (rt.active.isAnalysisInFlight() || rt.organizer.isAnalysisInFlight()) {
                    busy = true;
                    break;
                }
            }
            if (!busy) break;
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return ok;
    }

    /** 插件卸载：停止并关闭所有会话客户端。 */
    public void disposeAllForUnload() {
        stopAndDisposeAll();
        open.clear();
        cardPanel.removeAll();
    }

    // ================= 查询 =================

    public ActiveAnalysisPanel selectedPanel() {
        SessionRuntime rt = selectedSid == null ? null : open.get(selectedSid);
        return rt == null ? null : rt.panel;
    }

    public AgentApiClient selectedClient() {
        SessionRuntime rt = selectedSid == null ? null : open.get(selectedSid);
        return rt == null ? null : rt.active;
    }

    public boolean hasSelectedSession() {
        return selectedSid != null && open.containsKey(selectedSid);
    }

    /** 所有打开的会话客户端（ACTIVE + ORGANIZER）：配置快照扇出与预热用。 */
    public List<AgentApiClient> allClients() {
        List<AgentApiClient> clients = new ArrayList<>();
        synchronized (open) {
            for (SessionRuntime rt : open.values()) {
                clients.add(rt.active);
                clients.add(rt.organizer);
            }
        }
        return clients;
    }

    public List<ActiveAnalysisPanel> allPanels() {
        List<ActiveAnalysisPanel> panels = new ArrayList<>();
        synchronized (open) {
            for (SessionRuntime rt : open.values()) {
                panels.add(rt.panel);
            }
        }
        return panels;
    }

    /** 设置页改了 Loop 开关后同步所有会话面板的勾选框。 */
    public void syncLoopCheckboxes(boolean enabled) {
        for (SessionRuntime rt : new ArrayList<>(open.values())) {
            rt.panel.syncLoopCheckbox(enabled);
        }
    }

    private static String abbreviate(String sid) {
        if (sid == null) return "(null)";
        return sid.length() <= 12 ? sid : sid.substring(0, 12) + "…";
    }

    // ================= 渲染 =================

    /**
     * 双行会话行渲染：标题 + 时间/轮次/状态，左侧圆点表示运行或已打开。
     * 不用 JLabel HTML —— Burp 的 LAF 不保证 HTML 渲染，曾出现整段标签源码的问题。
     */
    /** 会话状态圆点：自己画，避免 ● 字形在 Burp 字体里缺失显示成方框。 */
    private static final class DotIcon implements Icon {
        @Override
        public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(c.getForeground());
            g2.fillOval(x + 1, y + 1, 7, 7);
            g2.dispose();
        }

        @Override
        public int getIconWidth() {
            return 9;
        }

        @Override
        public int getIconHeight() {
            return 9;
        }
    }

    private final class SessionCellRenderer implements ListCellRenderer<SessionStore.Session> {
        private final JPanel root = new JPanel(new BorderLayout(6, 0));
        private final JLabel dot = new JLabel();
        private final JLabel titleLabel = new JLabel();
        private final JLabel metaLabel = new JLabel();
        private final Icon dotIcon = new DotIcon();
        private final Color metaColor = new Color(0x6b7280);
        private final Color runningColor = new Color(0x22a35a);
        private final Color idleOpenColor = new Color(0x9aa3b0);

        SessionCellRenderer() {
            root.setOpaque(true);
            root.setBorder(BorderFactory.createEmptyBorder(3, 6, 3, 6));
            dot.setPreferredSize(new Dimension(12, 30));
            dot.setVerticalAlignment(SwingConstants.CENTER);

            JPanel textCol = new JPanel();
            textCol.setLayout(new BoxLayout(textCol, BoxLayout.Y_AXIS));
            textCol.setOpaque(false);
            titleLabel.setFont(titleLabel.getFont().deriveFont(Font.BOLD));
            metaLabel.setFont(metaLabel.getFont().deriveFont(Font.PLAIN,
                    Math.max(9f, metaLabel.getFont().getSize2D() - 2f)));
            titleLabel.setAlignmentX(LEFT_ALIGNMENT);
            metaLabel.setAlignmentX(LEFT_ALIGNMENT);
            textCol.add(Box.createVerticalStrut(2));
            textCol.add(titleLabel);
            textCol.add(Box.createVerticalStrut(1));
            textCol.add(metaLabel);

            root.add(dot, BorderLayout.WEST);
            root.add(textCol, BorderLayout.CENTER);
        }

        @Override
        public Component getListCellRendererComponent(JList<? extends SessionStore.Session> list,
                                                      SessionStore.Session s, int index,
                                                      boolean isSelected, boolean cellHasFocus) {
            SessionRuntime rt = s == null ? null : open.get(s.id());
            boolean running = rt != null && rt.isRunning();
            Color fg = isSelected ? list.getSelectionForeground() : list.getForeground();
            root.setBackground(isSelected ? list.getSelectionBackground() : list.getBackground());

            titleLabel.setText(s == null ? "" : s.title());
            titleLabel.setForeground(fg);
            metaLabel.setText(s == null ? "" : (s.lastTime() == null ? "" : s.lastTime())
                    + " · " + s.turnCount() + " 轮" + (running ? " · 运行中" : (rt != null ? " · 已打开" : "")));
            metaLabel.setForeground(isSelected ? fg : metaColor);

            boolean dotVisible = running || rt != null;
            dot.setIcon(dotVisible ? dotIcon : null);
            dot.setForeground(running ? runningColor : idleOpenColor);

            root.setToolTipText(s == null ? null : s.title() + "\n" + s.createdTime() + " · " + s.turnCount() + " 轮"
                    + (running ? "\n运行中（后台继续）" : ""));
            return root;
        }
    }
}
