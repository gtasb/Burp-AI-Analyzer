package com.ai.analyzer.ui.active;

import com.ai.analyzer.ui.UIStyles;
import com.ai.analyzer.util.MarkdownRenderer;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.nio.file.Path;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * 主动模式的会话时间线：用户消息、主动分析、整理 agent、工具调用都按消息块排列，
 * 类似 Claude Code / Codex 的会话视图。
 */
public class ChatTimeline extends JPanel {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");

    private final JPanel content = new ScrollablePanel();
    private final JScrollPane scroll;
    private final JButton jumpToBottomButton;
    private AssistantBlock currentAssistant;
    private OrganizerBlock currentOrganizer;

    public ChatTimeline() {
        super(new BorderLayout());
        content.setLayout(new BoxLayout(content, BoxLayout.Y_AXIS));
        content.setBorder(new EmptyBorder(4, 6, 4, 6));
        scroll = new JScrollPane(content);
        scroll.setBorder(null);
        scroll.getVerticalScrollBar().setUnitIncrement(18);
        jumpToBottomButton = buildJumpToBottomButton();
        JPanel overlay = new JPanel(null) {
            @Override
            public void doLayout() {
                int w = getWidth();
                int h = getHeight();
                scroll.setBounds(0, 0, w, h);
                int size = 34;
                int x = Math.max(0, w - size - 18);
                int y = Math.max(0, h - size - 14);
                jumpToBottomButton.setBounds(x, y, size, size);
            }
        };
        overlay.setOpaque(false);
        overlay.add(jumpToBottomButton);
        overlay.add(scroll);
        scroll.setOpaque(false);
        add(overlay, BorderLayout.CENTER);
        scroll.getVerticalScrollBar().addAdjustmentListener(e -> updateJumpToBottomButton());
        scroll.getViewport().addChangeListener(e -> updateJumpToBottomButton());
    }

    private JButton buildJumpToBottomButton() {
        JButton b = new JButton(new DownArrowIcon());
        b.setToolTipText("跳到最新消息");
        b.setFocusable(false);
        b.setVisible(false);
        b.setMargin(new Insets(0, 0, 0, 0));
        b.setPreferredSize(new Dimension(34, 34));
        b.setContentAreaFilled(true);
        b.setBorderPainted(true);
        b.setOpaque(true);
        Color panelBg = UIManager.getColor("Panel.background");
        Color border = UIManager.getColor("Component.borderColor");
        if (border == null) border = UIStyles.SYSTEM_MSG_FG;
        b.setBackground(panelBg != null ? panelBg : Color.WHITE);
        b.setBorder(BorderFactory.createLineBorder(border, 1));
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        b.addActionListener(e -> scrollToBottom());
        return b;
    }

    /** 向下箭头的自定义绘制图标（不依赖字体字形，避免 Burp 主题缺字变成方框）。 */
    private static final class DownArrowIcon implements Icon {
        @Override
        public int getIconWidth() {
            return 16;
        }

        @Override
        public int getIconHeight() {
            return 16;
        }

        @Override
        public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                Color fg = c.getForeground();
                g2.setColor(fg != null ? fg : UIStyles.textColor());
                g2.setStroke(new BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                int cx = x + getIconWidth() / 2;
                g2.drawLine(cx, y + 2, cx, y + getIconHeight() - 4);
                g2.drawLine(cx - 4, y + getIconHeight() - 8, cx, y + getIconHeight() - 4);
                g2.drawLine(cx + 4, y + getIconHeight() - 8, cx, y + getIconHeight() - 4);
            } finally {
                g2.dispose();
            }
        }
    }

    private void scrollToBottom() {
        JScrollBar bar = scroll.getVerticalScrollBar();
        bar.setValue(Math.max(0, bar.getMaximum() - bar.getVisibleAmount()));
        updateJumpToBottomButton();
    }

    private void scheduleJumpButtonUpdate() {
        SwingUtilities.invokeLater(this::updateJumpToBottomButton);
    }

    private void updateJumpToBottomButton() {
        if (jumpToBottomButton == null) return;
        JScrollBar bar = scroll.getVerticalScrollBar();
        int max = bar.getMaximum();
        int visible = bar.getVisibleAmount();
        int value = bar.getValue();
        boolean hasOverflow = max > visible + 4;
        boolean awayFromBottom = hasOverflow && (max - visible - value) > 24;
        if (jumpToBottomButton.isVisible() != awayFromBottom) {
            jumpToBottomButton.setVisible(awayFromBottom);
            if (jumpToBottomButton.getParent() != null) {
                jumpToBottomButton.getParent().repaint();
            }
        }
    }

    private java.util.List<Component> liveSnapshot;
    private boolean showingHistory;

    public void clear() {
        liveSnapshot = null;
        showingHistory = false;
        content.removeAll();
        currentAssistant = null;
        currentOrganizer = null;
        content.revalidate();
        content.repaint();
    }

    /** 进入历史回看模式：保存当前会话流，稍后可 {@link #restoreLive()} 恢复。 */
    public void showHistoryMode() {
        if (showingHistory) return;
        java.util.List<Component> snapshot = new ArrayList<>();
        for (Component c : content.getComponents()) {
            snapshot.add(c);
        }
        liveSnapshot = snapshot;
        showingHistory = true;
        content.removeAll();
        currentAssistant = null;
        currentOrganizer = null;
        content.revalidate();
        content.repaint();
    }

    /** 退出历史回看，恢复被保存的会话流。没有快照时等于 clear。 */
    public void restoreLive() {
        if (!showingHistory) return;
        showingHistory = false;
        java.util.List<Component> snapshot = liveSnapshot;
        liveSnapshot = null;
        content.removeAll();
        if (snapshot != null) {
            for (Component c : snapshot) {
                content.add(c);
            }
        }
        content.revalidate();
        content.repaint();
    }

    public boolean isShowingHistory() {
        return showingHistory;
    }

    public boolean isEmpty() {
        return content.getComponentCount() == 0;
    }

    /** 测试/调试通道：时间线内容容器。 */
    JPanel content() {
        return content;
    }

    /** 测试/调试：按顺序把所有卡片文本拼成纯文本（含标签、文本框）。 */
    public String dumpText() {
        StringBuilder sb = new StringBuilder();
        collectText(content, sb);
        return sb.toString();
    }

    private static void collectText(java.awt.Component c, StringBuilder sb) {
        if (c instanceof javax.swing.text.JTextComponent tc) {
            String t = tc.getText();
            if (t != null && !t.isEmpty()) sb.append(t).append('\n');
        } else if (c instanceof JLabel label && label.getText() != null && !label.getText().isBlank()) {
            sb.append(label.getText()).append('\n');
        }
        if (c instanceof java.awt.Container ct) {
            for (java.awt.Component child : ct.getComponents()) {
                collectText(child, sb);
            }
        }
    }

    /** 左侧强调条配色：用户=蓝（主题前景），agent=中性，报告=品牌蓝 */
    private static final Color ACCENT_USER = new Color(0x2a7de1);
    private static final Color ACCENT_AGENT = new Color(0x8a, 0x93, 0xa2);
    private static final Color ACCENT_ORGANIZER = new Color(0x7a, 0x9e, 0x7a);
    private static final Color ACCENT_REPORT = new Color(0x2a7de1);

    /** 用户消息折叠阈值：超过该行数显示「展开」按钮（CC 风格，长输入不霸屏） */
    private static final int USER_MSG_COLLAPSE_LINES = 6;
    /** 折叠态每行约多少字符（按 12f 字号经验值） */
    private static final int USER_MSG_CHARS_PER_LINE = 46;

    public void addUser(String text, String target) {
        Card card = new Card("你", target, ACCENT_USER);
        String content = text == null ? "" : text;
        card.setBody(buildUserBody(content, null));
        append(card);
    }

    /**
     * 用户消息正文：短文本直接显示；长文本（>6 行）折叠到 6 行 + 「展开 N 行」按钮，
     * 点击展开全文并变「收起」。双向切换都重建正文。
     */
    private JComponent buildUserBody(String content, Boolean expanded) {
        boolean isLong = content.length() > USER_MSG_COLLAPSE_LINES * USER_MSG_CHARS_PER_LINE;
        if (!isLong) {
            return userTextArea(content);
        }
        boolean open = Boolean.TRUE.equals(expanded);
        JTextArea area = userTextArea(open ? content : clipToLines(content, USER_MSG_COLLAPSE_LINES));
        if (!open) {
            area.setText(area.getText() + "\n…"); // 折叠尾标记
        }
        JPanel holder = new JPanel(new BorderLayout(0, 2));
        holder.setOpaque(false);
        holder.setAlignmentX(Component.LEFT_ALIGNMENT);
        holder.add(area, BorderLayout.CENTER);
        JButton toggle = new JButton(open ? "▾ 收起" : "▸ 展开 " + countLines(content) + " 行");
        toggle.setFont(toggle.getFont().deriveFont(10f));
        toggle.setMargin(new Insets(0, 4, 0, 4));
        toggle.setFocusable(false);
        toggle.setBorderPainted(false);
        toggle.setContentAreaFilled(false);
        toggle.setForeground(new Color(0x2a7de1));
        toggle.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        final boolean nextOpen = !open;
        toggle.addActionListener(e -> {
            java.awt.Container gp = holder.getParent();
            if (gp == null) return;
            JComponent replacement = buildUserBody(content, nextOpen);
            gp.removeAll();
            gp.add(replacement, BorderLayout.CENTER);
            gp.revalidate();
            gp.repaint();
            // 展开/收起后把视口滚回本卡片（避免停在远处看不到变化）
            SwingUtilities.invokeLater(() -> {
                JScrollBar bar = scroll.getVerticalScrollBar();
                if (bar != null) {
                    bar.setValue(Math.max(0, bar.getMaximum() - bar.getVisibleAmount()));
                }
            });
        });
        holder.add(toggle, BorderLayout.SOUTH);
        return holder;
    }

    private static JTextArea userTextArea(String text) {
        JTextArea body = new JTextArea(text == null ? "" : text);
        body.setEditable(false);
        body.setLineWrap(true);
        body.setWrapStyleWord(true);
        body.setOpaque(false);
        UIStyles.setFont(body, 12f, Font.PLAIN);
        body.setForeground(UIStyles.textColor());
        body.setMargin(new Insets(0, 0, 0, 0));
        body.setAlignmentX(Component.LEFT_ALIGNMENT);
        return body;
    }

    /** 估算换行后的行数（按每行约 46 字符 + 显式换行）。 */
    private static int countLines(String text) {
        if (text == null || text.isEmpty()) return 0;
        int lines = 0;
        for (String para : text.split("\n", -1)) {
            lines += Math.max(1, (para.length() + USER_MSG_CHARS_PER_LINE - 1) / USER_MSG_CHARS_PER_LINE);
        }
        return lines;
    }

    /** 折叠态裁剪：保留估算的前 maxLines 行内容。 */
    private static String clipToLines(String text, int maxLines) {
        if (text == null) return "";
        StringBuilder sb = new StringBuilder();
        int lines = 0;
        int i = 0;
        while (i < text.length() && lines < maxLines) {
            char c = text.charAt(i);
            sb.append(c);
            i++;
            if (c == '\n') {
                lines++;
            } else if (sb.length() % USER_MSG_CHARS_PER_LINE == 0) {
                // 估算的软换行（JTextArea 实际自动换行，这里只限制保留的字符量）
                lines++;
            }
        }
        return sb.toString();
    }

    public void addSystem(String text) {
        JLabel label = new JLabel(text == null ? "" : text);
        UIStyles.setFont(label, 11f, Font.PLAIN);
        label.setForeground(UIStyles.hintColor());
        label.setBorder(new EmptyBorder(2, 10, 2, 10));
        append(label);
    }

    /** 开始一条主动分析回复；返回流式句柄。 */
    public AssistantBlock startAssistant(String title) {
        Card card = new Card(title, null, ACCENT_AGENT);
        AssistantBlock block = new AssistantBlock(card, this::scheduleJumpButtonUpdate);
        currentAssistant = block;
        append(card);
        return block;
    }

    /**
     * 运行中插话：插到当前运行块之前（时间线顺序 = 用户说 → agent 听）。
     * 旧行为 addUser 追加到最底部，插话内容沉在滚动区外还被输入框挡住，
     * 用户看不到自己刚插的话。插话后同时把视口滚到插话卡，确保可见。
     */
    public void addInterjection(String text, String target) {
        Card card = new Card("你", target, ACCENT_USER);
        card.setBody(buildUserBody(text == null ? "" : text, null));
        card.setAlignmentX(Component.LEFT_ALIGNMENT);
        int insertAt = content.getComponentCount();
        if (currentAssistant != null) {
            for (int i = 0; i < content.getComponentCount(); i++) {
                if (content.getComponent(i) == currentAssistant.card) {
                    insertAt = i;
                    break;
                }
            }
        }
        if (insertAt > 0) {
            content.add(Box.createVerticalStrut(6), insertAt);
            insertAt++;
        }
        content.add(card, insertAt);
        content.revalidate();
        content.repaint();
        // 滚到插话卡可见（卡片在运行块之上，不追底部）
        SwingUtilities.invokeLater(() -> {
            Rectangle r = card.getBounds();
            if (r != null) content.scrollRectToVisible(r);
        });
    }

    public void finishAssistant() {
        currentAssistant = null;
    }

    /** 整理 agent 的事件行；同一轮共用一个整理块。 */
    public void addOrganizerEvent(String text) {
        if (currentOrganizer == null) {
            Card card = new Card("整理 agent", null, ACCENT_ORGANIZER);
            currentOrganizer = new OrganizerBlock(card);
            append(card);
        }
        currentOrganizer.addEvent(text);
    }

    public void finishOrganizer() {
        currentOrganizer = null;
    }

    /** 渲染整理报告（Markdown）。 */
    public void addReport(String markdown, Path file) {
        currentOrganizer = null;
        Card card = new Card("渗透测试报告", file == null ? null : file.getFileName().toString(),
                ACCENT_REPORT);
        JTextPane body = markdownPane();
        try {
            MarkdownRenderer.renderMarkdown(body, markdown == null ? "" : markdown);
        } catch (Exception e) {
            body.setText(markdown == null ? "" : markdown);
        }
        card.setBody(body);
        appendWithGap(card);
    }

    /** 历史记录回放：一次 run 的用户提示 + 结果。 */
    public void replayRun(String time, String method, String url, String prompt, String result) {
        String target = (method == null ? "" : method + " ")
                + (url == null ? "" : url);
        addSystem("历史记录 · " + (time == null ? "" : time));
        addUser(prompt == null ? "" : prompt, target.trim());
        Card card = new Card("主动分析", null, ACCENT_AGENT);
        JTextPane body = markdownPane();
        try {
            MarkdownRenderer.renderMarkdown(body, result == null || result.isBlank() ? "(无输出)" : result);
        } catch (Exception e) {
            body.setText(result == null ? "" : result);
        }
        card.setBody(body);
        append(card);
    }

    // ================= 内部组件 =================

    private void append(JComponent component) {
        appendWithGap(component);
    }

    private void appendWithGap(JComponent component) {
        boolean pinned = isAtBottom();
        if (content.getComponentCount() > 0) {
            content.add(Box.createVerticalStrut(6));
        }
        component.setAlignmentX(Component.LEFT_ALIGNMENT);
        content.add(component);
        content.revalidate();
        content.repaint();
        if (pinned) {
            SwingUtilities.invokeLater(() -> scroll.getVerticalScrollBar()
                    .setValue(scroll.getVerticalScrollBar().getMaximum()));
        }
    }

    private boolean isAtBottom() {
        JScrollBar bar = scroll.getVerticalScrollBar();
        return bar.getValue() + bar.getVisibleAmount() >= bar.getMaximum() - 40;
    }

    private static JTextPane markdownPane() {
        JTextPane pane = new JTextPane();
        pane.setEditable(false);
        pane.setOpaque(false);
        pane.setContentType("text/plain");
        pane.setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
        return pane;
    }

    /** 左侧强调条颜色：暗色主题下略微提亮，避免深色底上消失。 */
    private static Color themed(Color accent) {
        Color panel = UIManager.getColor("Panel.background");
        if (panel != null) {
            double lum = 0.299 * panel.getRed() + 0.587 * panel.getGreen() + 0.114 * panel.getBlue();
            if (lum < 128) {
                return accent.brighter();
            }
        }
        return accent;
    }

    /** 消息卡片：标题 + 可选副标题 + 正文。细左边条（CC 风格）取代粗边框盒子。 */
    private static final class Card extends JPanel {
        private final JPanel bodyHolder = new JPanel(new BorderLayout());
        private final JLabel status = new JLabel("");

        Card(String title, String subtitle, Color accent) {
            super(new BorderLayout(4, 4));
            setOpaque(false);
            // 左侧 3px 强调条 + 细上分割感的轻量卡片；背景跟随主题（不叠硬编码色块）
            Color line = themed(accent);
            setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createMatteBorder(0, 3, 0, 0, line),
                    new EmptyBorder(4, 8, 4, 6)));

            JPanel header = new JPanel(new BorderLayout(8, 0));
            header.setOpaque(false);
            JLabel titleLabel = new JLabel(title == null ? "" : title);
            UIStyles.setFont(titleLabel, 11f, Font.BOLD);
            titleLabel.setForeground(UIStyles.textColor());
            header.add(titleLabel, BorderLayout.WEST);

            JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
            right.setOpaque(false);
            if (subtitle != null && !subtitle.isBlank()) {
                JLabel sub = new JLabel(subtitle);
                UIStyles.setFont(sub, 11f, Font.PLAIN);
                sub.setForeground(UIStyles.hintColor());
                right.add(sub);
            }
            status.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
            status.setForeground(UIStyles.hintColor());
            right.add(status);
            JLabel time = new JLabel(LocalTime.now().format(TIME));
            UIStyles.setFont(time, 10f, Font.PLAIN);
            time.setForeground(UIStyles.hintColor());
            right.add(time);
            header.add(right, BorderLayout.EAST);

            add(header, BorderLayout.NORTH);
            bodyHolder.setOpaque(false);
            add(bodyHolder, BorderLayout.CENTER);
        }

        void setBody(JComponent body) {
            bodyHolder.removeAll();
            bodyHolder.add(body, BorderLayout.CENTER);
            bodyHolder.revalidate();
        }

        void setStatus(String text) {
            status.setText(text == null ? "" : text);
        }
    }

    /** 主动分析消息：文本段与工具行按到达顺序交错（CC 风格），收尾逐段渲染 Markdown。 */
    public static final class AssistantBlock {

        /**
         * 单次工具调用的行：状态 + 工具名 + 参数（超一行自动折叠）+ 结束时间。
         * 参数超过一行时折叠为单行摘要 + 「展开」链接，点击展开/收起。
         */
        private static final class ToolRow extends JPanel {
            final String toolName;
            private final JLabel status = new JLabel();
            private final JLabel name = new JLabel();
            private final JTextArea argsArea = new JTextArea();
            private final JScrollPane argsScroll;
            private final JLabel time = new JLabel();
            private final JPanel headRow = new JPanel(new BorderLayout(4, 0));
            private final JButton expandLink = new JButton();
            private static final int MAX_ARGS_HEIGHT = 260;
            /** 一行的近似字符数（11f 字体，中文约 11px/字） */
            private static final int ONE_LINE_CHARS = 80;
            private boolean expanded = false;
            private String fullArgs = "";
            // ===== 工具输出（TOOL_OUTPUT）：独立折叠区 =====
            private final JTextArea outputArea = new JTextArea();
            private final JScrollPane outputScroll;
            private final JButton outputLink = new JButton();
            private String fullOutput = "";
            private boolean outputExpanded = false;
            private boolean running;
            private static final int MAX_OUTPUT_HEIGHT = 260;

            ToolRow(String toolName) {
                this.toolName = toolName;
                setOpaque(false);
                setBorder(new EmptyBorder(1, 6, 1, 2));
                setAlignmentX(Component.LEFT_ALIGNMENT);

                JPanel head = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
                head.setOpaque(false);
                status.setFont(new Font("Microsoft YaHei", Font.BOLD, 11));
                UIStyles.setFont(name, 11f, Font.BOLD);
                name.setText(toolName);
                head.add(status);
                head.add(name);

                // 展开/收起链接
                expandLink.setFont(expandLink.getFont().deriveFont(10f));
                expandLink.setForeground(new Color(0x2a7de1));
                expandLink.setBorderPainted(false);
                expandLink.setContentAreaFilled(false);
                expandLink.setMargin(new Insets(0, 2, 0, 2));
                expandLink.setFocusable(false);
                expandLink.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                expandLink.setVisible(false);
                expandLink.addActionListener(e -> toggleExpand());
                head.add(expandLink);

                argsArea.setEditable(false);
                argsArea.setLineWrap(true);
                argsArea.setWrapStyleWord(true);
                argsArea.setOpaque(false);
                UIStyles.setFont(argsArea, 11f, Font.PLAIN);
                argsArea.setForeground(UIStyles.hintColor());
                argsArea.setBorder(new EmptyBorder(0, 2, 0, 0));
                argsArea.setMargin(new Insets(0, 0, 0, 0));

                argsScroll = new JScrollPane(argsArea);
                argsScroll.setVerticalScrollBarPolicy(JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED);
                argsScroll.setHorizontalScrollBarPolicy(JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
                argsScroll.setOpaque(false);
                argsScroll.getViewport().setOpaque(false);
                argsScroll.getViewport().setBorder(null);
                argsScroll.setBorder(null);
                argsScroll.setAlignmentX(Component.LEFT_ALIGNMENT);
                argsScroll.setVisible(false);

                time.setFont(new Font("Microsoft YaHei", Font.PLAIN, 10));
                time.setForeground(UIStyles.hintColor());

                headRow.setOpaque(false);
                headRow.add(head, BorderLayout.WEST);
                headRow.add(time, BorderLayout.EAST);

                setLayout(new javax.swing.BoxLayout(this, javax.swing.BoxLayout.Y_AXIS));
                headRow.setAlignmentX(Component.LEFT_ALIGNMENT);
                add(headRow);
                add(argsScroll);

                // 输出折叠链接（与参数链接并排；无输出时不可见）
                outputLink.setFont(outputLink.getFont().deriveFont(10f));
                outputLink.setForeground(new Color(0x2a7de1));
                outputLink.setBorderPainted(false);
                outputLink.setContentAreaFilled(false);
                outputLink.setMargin(new Insets(0, 2, 0, 2));
                outputLink.setFocusable(false);
                outputLink.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                outputLink.setVisible(false);
                outputLink.addActionListener(e -> toggleOutputExpand());
                head.add(outputLink);

                outputArea.setEditable(false);
                outputArea.setLineWrap(true);
                outputArea.setWrapStyleWord(true);
                outputArea.setOpaque(false);
                UIStyles.setFont(outputArea, 11f, Font.PLAIN);
                outputArea.setForeground(UIStyles.hintColor());
                outputArea.setBorder(new EmptyBorder(0, 2, 0, 0));
                outputArea.setMargin(new Insets(0, 0, 0, 0));
                outputScroll = new JScrollPane(outputArea);
                outputScroll.setVerticalScrollBarPolicy(JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED);
                outputScroll.setHorizontalScrollBarPolicy(JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
                outputScroll.setOpaque(false);
                outputScroll.getViewport().setOpaque(false);
                outputScroll.getViewport().setBorder(null);
                outputScroll.setBorder(null);
                outputScroll.setAlignmentX(Component.LEFT_ALIGNMENT);
                outputScroll.setVisible(false);
                add(outputScroll);
            }

            /** TOOL_OUTPUT 到达：默认折叠为单行摘要，点击展开/收起。 */
            void setOutput(String output) {
                fullOutput = output == null ? "" : output.trim();
                if (fullOutput.isEmpty()) return;
                outputExpanded = false;
                outputArea.setText(collapseToOneLine(fullOutput));
                outputLink.setText("▸ 输出");
                outputLink.setVisible(true);
                outputScroll.setVisible(true);
                revalidate();
                repaint();
            }

            private void toggleOutputExpand() {
                outputExpanded = !outputExpanded;
                if (outputExpanded) {
                    outputArea.setText(fullOutput);
                    outputLink.setText("▾ 输出");
                } else {
                    outputArea.setText(collapseToOneLine(fullOutput));
                    outputLink.setText("▸ 输出");
                }
                revalidate();
                repaint();
            }

            private void toggleExpand() {
                expanded = !expanded;
                if (expanded) {
                    argsArea.setText(fullArgs);
                    argsScroll.setVisible(true);
                    expandLink.setText("▾");
                } else {
                    argsArea.setText(collapseToOneLine(fullArgs));
                    argsScroll.setVisible(true);
                    expandLink.setText("▸");
                }
                revalidate();
                repaint();
            }

            /** 折叠为单行：截断到约 ONE_LINE_CHARS 字符 + … */
            private static String collapseToOneLine(String args) {
                String oneLine = args.replaceAll("\\s+", " ").trim();
                if (oneLine.length() <= ONE_LINE_CHARS) return oneLine;
                return oneLine.substring(0, ONE_LINE_CHARS) + "…";
            }

            /** 判断参数是否超过一行 */
            private static boolean isMultiLine(String args) {
                if (args.contains("\n")) return true;
                String oneLine = args.replaceAll("\\s+", " ").trim();
                return oneLine.length() > ONE_LINE_CHARS;
            }

            @Override
            public Dimension getPreferredSize() {
                Dimension d = super.getPreferredSize();
                if (argsScroll.isVisible() || outputScroll.isVisible()) {
                    int argHeight;
                    if (argsScroll.isVisible()) {
                        if (expanded) {
                            argHeight = Math.min(argsArea.getPreferredSize().height, MAX_ARGS_HEIGHT);
                        } else {
                            // 折叠态：固定一行高
                            argHeight = argsArea.getFontMetrics(argsArea.getFont()).getHeight() + 2;
                        }
                    } else {
                        argHeight = 0;
                    }
                    int outHeight = 0;
                    if (outputScroll.isVisible()) {
                        outHeight = outputExpanded
                                ? Math.min(outputArea.getPreferredSize().height, MAX_OUTPUT_HEIGHT)
                                : outputArea.getFontMetrics(outputArea.getFont()).getHeight() + 2;
                    }
                    d = new Dimension(d.width, headRow.getPreferredSize().height + argHeight + outHeight + 2);
                }
                return d;
            }

            boolean isRunning() {
                return running;
            }

            void update(String args, boolean running, boolean failed) {
                this.running = running;
                status.setText(running ? "调用中" : failed ? "失败" : "完成");
                status.setForeground(failed ? UIStyles.DANGER : running ? UIStyles.hintColor() : UIStyles.textColor());
                name.setForeground(failed ? UIStyles.DANGER : UIStyles.textColor());
                if (args != null && !args.isBlank()) {
                    fullArgs = args.trim();
                    if (isMultiLine(fullArgs)) {
                        // 超一行：默认折叠
                        expanded = false;
                        argsArea.setText(collapseToOneLine(fullArgs));
                        expandLink.setText("▸");
                        expandLink.setVisible(true);
                    } else {
                        // 一行内：直接显示，无展开链接
                        expanded = true;
                        argsArea.setText(fullArgs);
                        expandLink.setVisible(false);
                    }
                    argsScroll.setVisible(true);
                }
                if (!running) {
                    time.setText(LocalTime.now().format(TIME));
                }
                revalidate();
                repaint();
            }
        }

        /** 一个文本段：流式期间纯文本追加，finish() 时整段 Markdown 重渲染。
         *  完成后超过一行（TEXT_SECTION_COLLAPSE_LINES 行）的段自动折叠为
         *  首行摘要 + ▸（点击展开全文/▾ 收起）——CC 风格，分析长文不霸屏。
         *  折叠实现用 JTextPane 的内嵌组件（JToggleButton 置于段首），
         *  不改变 TextSection 自身的类层次（交错/配对逻辑依赖它）。 */
        private static final class TextSection extends JTextPane {
            private int streamedChars;
            /** 折叠态阈值：渲染后的段超过该行数才可折叠 */
            private static final int COLLAPSE_LINES = 2;
            private String renderedFull;
            private boolean collapsed;

            TextSection() {
                setEditable(false);
                setOpaque(false);
                setContentType("text/plain");
                setFont(new Font("Microsoft YaHei", Font.PLAIN, 12));
                setAlignmentX(Component.LEFT_ALIGNMENT);
                setBorder(new EmptyBorder(0, 2, 0, 2));
                // 压掉 JTextPane 默认 margin(3,3,3,3)——空段不再占 6px、
                // 有内容的段与工具行的间隙也只有 1 行
                setMargin(new Insets(0, 0, 0, 0));
            }

            void appendDelta(String delta) {
                try {
                    getDocument().insertString(getDocument().getLength(), delta, null);
                    streamedChars += delta.length();
                } catch (Exception ignored) {
                }
            }

            int streamedChars() {
                return streamedChars;
            }

            /** 重试回滚：把该段恢复到检查点文本，并重置流式计数。 */
            void resetTo(String text) {
                String t = text == null ? "" : text;
                setText("");
                try {
                    getDocument().insertString(0, t, null);
                } catch (Exception ignored) {
                }
                streamedChars = t.length();
            }

            /**
             * 高度自算（不依赖 super.getPreferredSize()）：
             * FlatTextPaneUI 的 pref 依赖组件当前 size——BoxLayout 首次布局时
             * size=0 → pref=0 → 分配 0 高 → 永远 0（线上实锤：textLen=171 但
             * pref height=0，setSize 后立刻变 179）。这里按父容器宽度 + 字体
             * 度量独立估算换行行数，空段归零。
             */
            @Override
            public Dimension getPreferredSize() {
                int docLen = getDocument().getLength();
                if (docLen == 0) {
                    return new Dimension(0, 0);
                }
                // 宽度：优先用父容器实际宽度（布局已分配），否则用一个合理默认
                int width = getWidth();
                if (width <= 0 && getParent() != null) {
                    width = getParent().getWidth();
                }
                if (width <= 0) width = 600;
                width = Math.max(width - 8, 100); // 减去 border/margin

                // 行数估算：显式换行 + 按字符宽度的软换行
                String text = getText();
                FontMetrics fm = getFontMetrics(getFont());
                int charW = Math.max(fm.charWidth('中'), 6); // 中文全角
                int charsPerLine = Math.max(width / charW, 10);
                int lines = 0;
                for (String para : text.split("\n", -1)) {
                    // 中英混排按平均字宽估算（偏保守，宁多勿少）
                    int est = 0;
                    for (int i = 0; i < para.length(); i++) {
                        est += fm.charWidth(para.charAt(i));
                    }
                    lines += Math.max(1, (est + width - 1) / width);
                }
                int lineH = fm.getHeight();
                int height = lines * lineH + 4;
                return new Dimension(width + 8, height);
            }

            /** 收尾：整段按 Markdown 重渲染（表格/代码块此时才成型）。异常记录而不是吞掉。 */
            void renderFinalMarkdown() {
                String text = getText();
                if (text.isBlank()) return;
                try {
                    setText("");
                    streamedChars = 0;
                    MarkdownRenderer.renderMarkdown(this, text);
                } catch (Exception e) {
                    // 渲染失败退回纯文本并记录（此前 catch(Exception ignored) 把失败静默吞掉，
                    // 用户看到的是「Markdown 完全没渲染」却无任何线索）
                    setText(text);
                    com.ai.analyzer.util.AppLogBuffer.error("ChatTimeline",
                            "Markdown 渲染失败，已退回纯文本: " + e, e);
                }
            }
        }

        private final Card card;
        private final Runnable onContentChanged;
        /** 交错容器：TextSection 与 ToolRow 按到达顺序排列 */
        private final JPanel flow = new JPanel();
        private final JLabel thinking = new JLabel(" ");
        /** 当前正在流式追加的文本段（工具行插入时冻结并开新段） */
        private TextSection currentText;
        /** 当前文本段对应 buffer 中的起点（工具行插入时冻结到当前长度） */
        private int sectionBaseOffset;
        private final StringBuilder buffer = new StringBuilder();
        private final javax.swing.Timer renderTimer;
        private volatile boolean dirty;
        private boolean finished;
        /** 当前显示中的「连接中断，正在自动重试」提示；重试恢复输出后自动移除 */
        private JLabel retryNotice;
        /** 插入提示时的 buffer 长度：后续恢复输出（buffer 增长）即移除提示 */
        private int retryNoticeAtBufferLen;
        /** 最近一次模型调用的检查点：流式重试失败时回滚到该状态 */
        private AttemptCheckpoint attemptCheckpoint;

        private static final class AttemptCheckpoint {
            final int bufferLen;
            final int flowCount;
            final int sectionBaseOffset;
            final TextSection currentText;
            final String thinkingText;

            AttemptCheckpoint(int bufferLen, int flowCount, int sectionBaseOffset,
                              TextSection currentText, String thinkingText) {
                this.bufferLen = bufferLen;
                this.flowCount = flowCount;
                this.sectionBaseOffset = sectionBaseOffset;
                this.currentText = currentText;
                this.thinkingText = thinkingText;
            }
        }

        /** 记录检查点（EDT）：每次模型调用开始时调用；失败重试时只回滚到该点。 */
        public void checkpointAttempt() {
            synchronized (buffer) {
                attemptCheckpoint = new AttemptCheckpoint(buffer.length(), flow.getComponentCount(),
                        sectionBaseOffset, currentText, thinking.getText());
            }
        }

        /**
         * 回滚到最近一次 {@link #checkpointAttempt()}（EDT）：移除本次失败尝试新增的工具行/文本段，
         * 截断缓冲并恢复检查点文本段，之前已完成的模型调用/工具调用输出原样保留。
         */
        public void rollbackAttempt() {
            AttemptCheckpoint cp = attemptCheckpoint;
            if (cp == null) return;
            attemptCheckpoint = null;
            dirty = false;
            while (flow.getComponentCount() > cp.flowCount) {
                flow.remove(flow.getComponentCount() - 1);
            }
            int len;
            synchronized (buffer) {
                if (buffer.length() > cp.bufferLen) buffer.setLength(cp.bufferLen);
                len = buffer.length();
            }
            sectionBaseOffset = cp.sectionBaseOffset;
            currentText = cp.currentText;
            int start = Math.min(Math.max(cp.sectionBaseOffset, 0), len);
            String slice;
            synchronized (buffer) {
                slice = buffer.substring(start);
            }
            currentText.resetTo(slice);
            thinking.setText(cp.thinkingText == null ? " " : cp.thinkingText);
            flow.revalidate();
            flow.repaint();
            card.setStatus("生成中…");
        }

        /**
         * 在流内插入「连接中断，正在自动重试」提示（EDT）：后续恢复输出排在其下方，
         * 并在下一次成功收到文本/思考/工具事件时自动移除，不会一直挂在时间线底部。
         */
        public void addRetryNotice(String text) {
            dirty = false;
            render();
            if (retryNotice != null) {
                flow.remove(retryNotice);
                retryNotice = null;
            }
            JLabel label = new JLabel(text == null ? "" : text);
            UIStyles.setFont(label, 11f, Font.PLAIN);
            label.setForeground(UIStyles.hintColor());
            label.setBorder(new EmptyBorder(2, 6, 2, 2));
            label.setAlignmentX(Component.LEFT_ALIGNMENT);
            flow.add(label);
            retryNotice = label;
            synchronized (buffer) {
                sectionBaseOffset = buffer.length();
                retryNoticeAtBufferLen = buffer.length();
            }
            currentText = new TextSection();
            flow.add(currentText);
            flow.revalidate();
            flow.repaint();
            card.setStatus("连接中断，正在重试…");
            scheduleContentChanged();
        }

        private void dismissRetryNotice() {
            if (retryNotice == null) return;
            flow.remove(retryNotice);
            retryNotice = null;
            // 检查点若是在提示插入之后打的，flowCount 含该提示；移除后同步扣掉，
            // 保证本次尝试随后再失败时 rollback 仍能准确移除新增的工具/文本段。
            AttemptCheckpoint cp = attemptCheckpoint;
            if (cp != null && cp.flowCount > flow.getComponentCount()) {
                attemptCheckpoint = new AttemptCheckpoint(cp.bufferLen, flow.getComponentCount(),
                        cp.sectionBaseOffset, cp.currentText, cp.thinkingText);
            }
            flow.revalidate();
            flow.repaint();
            card.setStatus(finished ? "完成" : "生成中…");
            scheduleContentChanged();
        }

        private void scheduleContentChanged() {
            if (onContentChanged != null) onContentChanged.run();
        }

        AssistantBlock(Card card, Runnable onContentChanged) {
            this.card = card;
            this.onContentChanged = onContentChanged;
            flow.setLayout(new BoxLayout(flow, BoxLayout.Y_AXIS));
            flow.setOpaque(false);
            currentText = new TextSection();
            flow.add(currentText);

            UIStyles.setFont(thinking, 11f, Font.PLAIN);
            thinking.setForeground(UIStyles.hintColor());
            thinking.setBorder(new EmptyBorder(2, 0, 2, 0));

            // 结构：思考行（顶部，收尾清空）+ 交错的正文/工具流
            thinking.setAlignmentX(Component.LEFT_ALIGNMENT);
            flow.setAlignmentX(Component.LEFT_ALIGNMENT);
            JPanel stack = new JPanel();
            stack.setLayout(new BoxLayout(stack, BoxLayout.Y_AXIS));
            stack.setOpaque(false);
            stack.add(thinking);
            stack.add(flow);
            card.setBody(stack);
            card.setStatus("生成中…");

            renderTimer = new javax.swing.Timer(180, e -> {
                if (dirty) {
                    dirty = false;
                    render();
                }
            });
            renderTimer.setRepeats(true);
            renderTimer.start();
        }

        public void append(String chunk) {
            if (chunk == null || chunk.isEmpty()) return;
            synchronized (buffer) {
                buffer.append(chunk);
            }
            dirty = true;
            // 不再完全依赖 renderTimer：append 直接触发一次 EDT 渲染（180ms Timer
            // 只做节流兜底）。线上出现过「模型 51 chunk 全到 buffer、UI 零显示、
            // Timer 一次都没 tick」的情况（EDT 长忙或 Timer 失效都会导致），直接
            // invokeLater 让每次 chunk 都有机会上屏。
            SwingUtilities.invokeLater(this::renderOnce);
        }

        /** EDT 渲染入口：按 60ms 节流（chunk 频率远高于刷新率时合并帧）。 */
        private long lastRenderAt;
        private void renderOnce() {
            long now = System.currentTimeMillis();
            if (now - lastRenderAt < 60) {
                dirty = true; // 让 Timer 兜底
                return;
            }
            lastRenderAt = now;
            dirty = false;
            render();
        }

        /** 已累积的完整文本（用于会话历史持久化）。 */
        public String text() {
            synchronized (buffer) {
                return buffer.toString();
            }
        }

        public void setThinking(String text) {
            if (text == null) return;
            String compact = text.replaceAll("\\s+", " ").trim();
            if (compact.length() > 160) compact = compact.substring(0, 159) + "…";
            thinking.setText(compact.isEmpty() ? " " : "思考：" + compact);
            if (!compact.isEmpty() && retryNotice != null) {
                dismissRetryNotice();
            }
        }

        /**
         * 工具调用行：冻结当前文本段（让它与工具行在时间顺序上各归各位），
         * 插入/更新工具行，随后新开一个文本段接收后续文字。
         * 同名工具的 START（含参数）与 END 更新同一行。
         */
        public void addTool(String name, String args, boolean running) {
            addTool(name, args, running, false);
        }

        public void addTool(String name, String args, boolean running, boolean failed) {
            String tool = name == null || name.isBlank() ? "tool" : name;
            // 先把当前段的挂起文本冲出来（冻结的段必须是完整的）
            dirty = false;
            render();
            // 重试恢复后成功产出工具调用：移除「连接中断」提示，避免残留
            dismissRetryNotice();
            // 复用规则：从后往前找同名 ToolRow，且它与末尾之间只有「空文本段」
            // （START 后 END 事件通常紧跟，中间不会出现新正文）——则 END 更新那一行；
            // 否则一律新建（同名工具的第二次调用是新调用，必须有自己的行 + 新文本段）
            ToolRow row = null;
            for (int i = flow.getComponentCount() - 1; i >= 0; i--) {
                java.awt.Component c = flow.getComponent(i);
                if (c instanceof TextSection ts && ts.getText().isBlank()) {
                    continue; // 空段不阻断配对
                }
                if (c instanceof ToolRow tr && tr.toolName.equals(tool) && tr.isRunning()) {
                    row = tr;
                }
                break; // 遇到非空文本段或不同工具行：配对终止
            }
            if (row == null) {
                row = new ToolRow(tool);
                flow.add(row);
                // 工具行之后新开文本段：后续文本插到工具行下面而不是上面
                synchronized (buffer) {
                    sectionBaseOffset = buffer.length();
                }
                currentText = new TextSection();
                flow.add(currentText);
            }
            row.update(args, running, failed);
            flow.revalidate();
            flow.repaint();
            scheduleContentChanged();
        }

        /** TOOL_OUTPUT：按 addTool 同样的配对规则找最近同名工具行，把输出挂上去（默认折叠）。 */
        public void addToolOutput(String name, String output) {
            if (output == null || output.isBlank()) return;
            dirty = false;
            render();
            String tool = name == null || name.isBlank() ? "tool" : name;
            for (int i = flow.getComponentCount() - 1; i >= 0; i--) {
                java.awt.Component c = flow.getComponent(i);
                if (c instanceof TextSection ts && ts.getText().isBlank()) {
                    continue; // 空段不阻断配对
                }
                if (c instanceof ToolRow tr && tr.toolName.equals(tool)) {
                    tr.setOutput(output);
                    flow.revalidate();
                    flow.repaint();
                    scheduleContentChanged();
                }
                break; // 遇到非空文本段或不同工具行：配对终止（输出找不到主则丢弃，避免错挂）
            }
        }

        public void finish() {
            dirty = true;
            render();
            renderTimer.stop();
            thinking.setText(" ");
            finished = true;
            if (retryNotice != null) {
                // 本轮结束仍残留的提示不再保留在时间线里（失败信息由上层单独展示）
                flow.remove(retryNotice);
                retryNotice = null;
                flow.revalidate();
                flow.repaint();
            }
            // 每个文本段分别做 Markdown 渲染（分段后每段独立解析，跨工具行的
            // 表格/代码块各自完整，不会因工具行插入被拆断）
            for (int i = 0; i < flow.getComponentCount(); i++) {
                java.awt.Component c = flow.getComponent(i);
                if (c instanceof TextSection section) {
                    section.renderFinalMarkdown();
                }
            }
            card.setStatus("完成");
            scheduleContentChanged();
        }

        /** 流式帧：把 buffer 中本段起点之后的新增字符以纯文本追加到当前文本段。 */
        private void render() {
            String snapshot;
            synchronized (buffer) {
                snapshot = buffer.toString();
            }
            if (snapshot.isEmpty()) return;
            if (retryNotice != null && snapshot.length() > retryNoticeAtBufferLen) {
                // 重试已恢复并产出新文本：移除「连接中断」提示
                dismissRetryNotice();
            }
            String expected = snapshot.substring(Math.min(sectionBaseOffset, snapshot.length()));
            int have = currentText.streamedChars();
            if (expected.length() > have) {
                currentText.appendDelta(expected.substring(have));
            }
            if (retryNotice == null) {
                card.setStatus("生成中… " + snapshot.length() + " 字符");
            }
            scheduleContentChanged();
        }
    }

    /** 整理 agent 消息：默认折叠（用户不该盯着整理过程看）。
     *  折叠态只显示状态 + 最新一行摘要 + ▸ 展开；展开后是完整事件列表（限高滚动）。
     *  背景：旧行为把每条事件都平铺出来，几十条事件把主 agent 的结论顶出视口，
     *  且注意力被吸走（用户反馈：整理行为应默认隐藏）。 */
    private static final class OrganizerBlock {
        private final Card card;
        private final JPanel lines = new JPanel();
        private final JScrollPane scroll;
        private final JLabel latest = new JLabel();
        private final JButton expand = new JButton("▸ 展开整理过程");
        private final JPanel collapsedPane = new JPanel(new BorderLayout());
        private final JPanel expandedPane = new JPanel(new BorderLayout());
        private int count;
        private boolean expanded;

        OrganizerBlock(Card card) {
            this.card = card;
            lines.setLayout(new BoxLayout(lines, BoxLayout.Y_AXIS));
            lines.setOpaque(false);

            scroll = new JScrollPane(lines);
            scroll.setBorder(null);
            scroll.getVerticalScrollBar().setUnitIncrement(16);
            scroll.setPreferredSize(new Dimension(10, 220)); // 展开态限高，不霸屏

            latest.setFont(new Font("Microsoft YaHei", Font.PLAIN, 11));
            latest.setForeground(UIStyles.hintColor());
            latest.setBorder(new EmptyBorder(1, 2, 1, 2));

            expand.setFont(expand.getFont().deriveFont(10f));
            expand.setMargin(new Insets(0, 4, 0, 4));
            expand.setFocusable(false);
            expand.setBorderPainted(false);
            expand.setContentAreaFilled(false);
            expand.setForeground(new Color(0x2a7de1));
            expand.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            expand.addActionListener(e -> setExpanded(!expanded));

            JPanel latestRow = new JPanel(new BorderLayout(8, 0));
            latestRow.setOpaque(false);
            latestRow.add(latest, BorderLayout.CENTER);
            latestRow.add(expand, BorderLayout.EAST);

            collapsedPane.setOpaque(false);
            collapsedPane.add(latestRow, BorderLayout.CENTER);
            card.setBody(collapsedPane); // 默认折叠
            card.setStatus("整理中…");
        }

        void addEvent(String text) {
            String timestamp = LocalTime.now().format(TIME);
            String line = "[" + timestamp + "] " + (text == null ? "" : text);
            JLabel row = new JLabel(line);
            UIStyles.setFont(row, 11f, Font.PLAIN);
            row.setForeground(UIStyles.textColor());
            row.setBorder(new EmptyBorder(1, 2, 1, 2));
            lines.add(row);
            count++;
            if (count > 200) {
                lines.remove(0);
                count--;
            }
            // 折叠态只更新单行摘要（截断防溢出）
            latest.setText(line.length() > 120 ? line.substring(0, 119) + "…" : line);
            lines.revalidate();
            card.setStatus("整理中…");
            if (expanded) {
                scroll.getVerticalScrollBar().setValue(scroll.getVerticalScrollBar().getMaximum());
            }
        }

        private void setExpanded(boolean e) {
            expanded = e;
            expand.setText(e ? "▾ 收起整理过程" : "▸ 展开整理过程");
            card.setBody(e ? expandedPane : collapsedPane);
            if (e) {
                expandedPane.setOpaque(false);
                expandedPane.add(scroll, BorderLayout.CENTER);
            }
            card.revalidate();
            card.repaint();
        }
    }

    /** 内容面板跟随视口宽度，避免 BoxLayout 下组件不换行。 */
    private static final class ScrollablePanel extends JPanel implements Scrollable {
        @Override
        public Dimension getPreferredScrollableViewportSize() {
            return getPreferredSize();
        }

        @Override
        public int getScrollableUnitIncrement(Rectangle visibleRect, int orientation, int direction) {
            return 18;
        }

        @Override
        public int getScrollableBlockIncrement(Rectangle visibleRect, int orientation, int direction) {
            return Math.max(visibleRect.height - 40, 40);
        }

        @Override
        public boolean getScrollableTracksViewportWidth() {
            return true;
        }

        @Override
        public boolean getScrollableTracksViewportHeight() {
            return false;
        }
    }
}
