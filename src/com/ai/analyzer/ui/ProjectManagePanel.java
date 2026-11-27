package com.ai.analyzer.ui;

import com.ai.analyzer.project.Project;
import com.ai.analyzer.project.ProjectManager;

import javax.swing.*;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import java.awt.*;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.function.Consumer;

/**
 * 项目管理：左侧项目表，右侧详情表单。不再使用时调用 {@link #dispose()}。
 */
public class ProjectManagePanel extends JPanel {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final ProjectManager pm;
    /** 切换项目要先收尾前台 agent，由宿主统一执行。 */
    private final Consumer<String> switcher;
    private final ProjectTableModel tableModel = new ProjectTableModel();
    private final JTable table = new JTable(tableModel);
    private final ProjectFields fields = new ProjectFields();
    private final JTextField idField = readOnlyField();
    private final JTextField pathField = readOnlyField();
    private final JTextField assetField = readOnlyField();
    private final JTextArea noticeArea = plainText("");
    private final JButton saveButton = new JButton("保存修改");
    private final JButton activateButton = new JButton("设为当前");
    private final JButton deleteButton = new JButton("删除");
    private final JButton openDirButton = new JButton("打开项目目录");
    private final Consumer<ProjectManager.Change> listener = c -> {
        if (c == ProjectManager.Change.PROJECTS || c == ProjectManager.Change.SWITCHED) {
            SwingUtilities.invokeLater(this::refresh);
        }
    };

    /** 表单正在编辑的项目，载入时的快照；null 表示表单为空。 */
    private Project editing;
    private boolean updatingSelection;

    public ProjectManagePanel(ProjectManager pm, Consumer<String> switcher) {
        this.pm = pm;
        this.switcher = switcher;
        setLayout(new BorderLayout(5, 5));
        setBorder(BorderFactory.createEmptyBorder(10, 10, 10, 10));

        JSplitPane split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, buildTable(), buildForm());
        split.setResizeWeight(0.45);
        split.setDividerLocation(400);
        add(split, BorderLayout.CENTER);

        pm.addListener(listener);
        refresh();
    }

    /** 注销监听；之后本组件不再随项目变化刷新。 */
    public void dispose() {
        pm.removeListener(listener);
    }

    // ========== 界面 ==========

    private JComponent buildTable() {
        DefaultTableCellRenderer renderer = new DefaultTableCellRenderer();
        renderer.putClientProperty("html.disable", Boolean.TRUE);
        table.setDefaultRenderer(Object.class, renderer);
        table.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        table.setFillsViewportHeight(true);
        table.setRowHeight(Math.max(table.getRowHeight(), 22));
        table.getTableHeader().setReorderingAllowed(false);
        table.getColumnModel().getColumn(0).setMaxWidth(50);
        table.getColumnModel().getColumn(1).setPreferredWidth(200);
        table.getColumnModel().getColumn(2).setPreferredWidth(130);
        table.getSelectionModel().addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting() && !updatingSelection) onRowSelected();
        });

        JButton newButton = new JButton("新建");
        newButton.addActionListener(e -> createProject());
        activateButton.addActionListener(e -> activateProject());
        deleteButton.addActionListener(e -> deleteProject());
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 5, 5));
        buttons.add(newButton);
        buttons.add(activateButton);
        buttons.add(deleteButton);

        JPanel panel = new JPanel(new BorderLayout());
        panel.setBorder(BorderFactory.createTitledBorder("项目"));
        panel.add(new JScrollPane(table), BorderLayout.CENTER);
        panel.add(buttons, BorderLayout.SOUTH);
        return panel;
    }

    private JComponent buildForm() {
        JPanel form = new JPanel(new GridBagLayout());
        fields.addTo(form);
        addRow(form, 3, "资产:", assetField, 0);
        addRow(form, 4, "ID:", idField, 0);
        addRow(form, 5, "存储路径:", pathField, 0);

        saveButton.addActionListener(e -> save());
        openDirButton.addActionListener(e -> openDirectory());
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 5, 5));
        buttons.add(saveButton);
        buttons.add(openDirButton);

        JPanel south = new JPanel(new BorderLayout());
        south.add(noticeArea, BorderLayout.NORTH);
        south.add(buttons, BorderLayout.SOUTH);

        JPanel panel = new JPanel(new BorderLayout());
        panel.setBorder(BorderFactory.createTitledBorder("详情"));
        panel.add(form, BorderLayout.CENTER);
        panel.add(south, BorderLayout.SOUTH);
        return panel;
    }

    private static void addRow(JPanel form, int row, String label, JComponent field, double weightY) {
        GridBagConstraints c = new GridBagConstraints();
        c.gridx = 0;
        c.gridy = row;
        c.insets = new Insets(3, 5, 3, 5);
        c.anchor = GridBagConstraints.NORTHWEST;
        form.add(new JLabel(label), c);
        c.gridx = 1;
        c.weightx = 1;
        c.weighty = weightY;
        c.fill = weightY > 0 ? GridBagConstraints.BOTH : GridBagConstraints.HORIZONTAL;
        form.add(field, c);
    }

    private static JTextField readOnlyField() {
        JTextField f = new JTextField();
        f.setEditable(false);
        return f;
    }

    // ========== 刷新与选中 ==========

    private void refresh() {
        Project latest = editing == null ? null : pm.get(editing.id());
        if (editing != null && isDirty()) {
            if (latest == null) {
                setNotice("该项目已被删除，未保存的内容暂时保留在表单中，可复制后再选择其他项目。");
            } else if (!sameContent(latest, editing)) {
                setNotice("该项目已在别处被修改，保存将覆盖那些修改。");
            }
        } else {
            loadForm(latest != null ? latest : pm.current().project());
        }
        reloadTable();
        updateButtons();
    }

    /** 重建表格并选中表单对应的行，不触发选中逻辑。 */
    private void reloadTable() {
        updatingSelection = true;
        try {
            tableModel.reload(pm.list(), pm.current().id());
        } finally {
            updatingSelection = false;
        }
        selectEditingRow();
    }

    private void selectEditingRow() {
        updatingSelection = true;
        try {
            int row = tableModel.indexOf(editing.id());
            if (row < 0) {
                table.clearSelection();
            } else {
                table.setRowSelectionInterval(row, row);
            }
        } finally {
            updatingSelection = false;
        }
    }

    private void onRowSelected() {
        int row = table.getSelectedRow();
        if (row < 0) {
            selectEditingRow(); // Ctrl+单击取消选中：保持表单与选中一致
            return;
        }
        String id = tableModel.rows.get(row).id();
        if (id.equals(editing.id())) return;
        if (!leaveForm()) {
            selectEditingRow();
            return;
        }
        Project p = pm.get(id);
        loadForm(p != null ? p : pm.current().project());
        reloadTable();
    }

    /** 离开当前表单前处理未保存的修改；返回 false 表示留在原处。 */
    private boolean leaveForm() {
        if (!isDirty()) return true;
        Object[] options = pm.get(editing.id()) != null
                ? new Object[]{"保存", "放弃修改", "取消"} : new Object[]{"放弃修改", "取消"};
        int choice = promptUnsaved("项目「" + editing.name() + "」有未保存的修改。", options);
        Object picked = choice >= 0 && choice < options.length ? options[choice] : "取消";
        if ("保存".equals(picked)) return save();
        return "放弃修改".equals(picked);
    }

    /** 包内可覆盖，便于无界面测试。 */
    int promptUnsaved(String message, Object[] options) {
        return JOptionPane.showOptionDialog(this, plainText(message), "未保存的修改",
                JOptionPane.DEFAULT_OPTION, JOptionPane.WARNING_MESSAGE, null, options, options[options.length - 1]);
    }

    private boolean isDirty() {
        return editing != null && fields.isDirty();
    }

    private static boolean sameContent(Project a, Project b) {
        return a.name().equals(b.name()) && a.description().equals(b.description()) && a.scope().equals(b.scope());
    }

    private void loadForm(Project p) {
        // 内容没变就不动输入框，避免刷新时打断光标
        if (editing == null || !p.id().equals(editing.id()) || !sameContent(p, editing) || fields.isDirty()) {
            fields.load(p);
        }
        editing = p;
        idField.setText(p.id());
        pathField.setText(pm.dataDir(p.id()).toString());
        pathField.setCaretPosition(0);
        setNotice("");
        loadAssetStats(p.id());
        updateButtons();
    }

    /** 只统计当前项目（其余项目的库不为统计而打开）；读库放到后台。 */
    private void loadAssetStats(String projectId) {
        var ctx = pm.current();
        if (!ctx.id().equals(projectId)) {
            assetField.setText("切换到该项目后显示");
            return;
        }
        assetField.setText("…");
        new SwingWorker<String, Void>() {
            @Override
            protected String doInBackground() {
                // 库还不存在就不打开：打开会建出空库（插件启动时根目录可能尚未确定）
                if (!java.nio.file.Files.exists(ctx.graph().dbFile())) return "0 个站点";
                return ctx.graph().listRoots().size() + " 个站点";
            }

            @Override
            protected void done() {
                if (editing == null || !editing.id().equals(projectId)) return;
                try {
                    assetField.setText(get());
                } catch (Exception e) {
                    assetField.setText("读取失败");
                }
                assetField.setCaretPosition(0);
            }
        }.execute();
    }

    private void setNotice(String text) {
        noticeArea.setText(text);
        noticeArea.setVisible(!text.isEmpty());
        revalidate();
    }

    private void updateButtons() {
        Project p = pm.get(editing.id());
        saveButton.setEnabled(p != null);
        openDirButton.setEnabled(p != null);
        activateButton.setEnabled(p != null && !p.id().equals(pm.current().id()));
        deleteButton.setEnabled(p != null && !p.isDefault());
        deleteButton.setToolTipText(p != null && p.isDefault() ? "默认项目不能删除" : null);
    }

    // ========== 操作 ==========

    private void createProject() {
        if (!leaveForm()) return;
        Project p = promptNewProject(this, pm);
        if (p == null) p = pm.get(editing.id()); // 取消新建：回到已保存的内容
        loadForm(p != null ? p : pm.current().project());
        reloadTable();
    }

    private boolean save() {
        try {
            loadForm(pm.update(editing.id(), fields.name(), fields.description(), fields.scope()));
            reloadTable();
            return true;
        } catch (IOException | IllegalArgumentException e) {
            showError(this, e.getMessage());
            return false;
        }
    }

    private void activateProject() {
        switcher.accept(editing.id());
    }

    private void deleteProject() {
        Project p = editing;
        if (p.id().equals(pm.current().id())) {
            showError(this, "这是当前项目，请先切换到其他项目再删除。");
            return;
        }
        if (!confirm(this, "删除项目", "确定删除项目「" + p.name() + "」？\n"
                + "该项目的全部会话与资产图谱会移入 projects/.trash 目录，可手工恢复。")) {
            return;
        }
        try {
            pm.delete(p.id());
        } catch (IOException | IllegalArgumentException e) {
            showError(this, e.getMessage());
        }
        if (pm.get(p.id()) == null) editing = null; // 用户已确认删除，不再保留表单内容
        refresh();
    }

    private void openDirectory() {
        Path dir;
        try {
            dir = pm.dataDir(editing.id());
        } catch (IllegalArgumentException e) {
            showError(this, e.getMessage());
            return;
        }
        if (!Desktop.isDesktopSupported() || !Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
            showError(this, "当前系统不支持打开目录，请手工访问:\n" + dir);
            return;
        }
        Thread t = new Thread(() -> {
            try {
                Desktop.getDesktop().open(dir.toFile());
            } catch (IOException | RuntimeException e) {
                SwingUtilities.invokeLater(() -> showError(this, "打开目录失败: " + e.getMessage()));
            }
        }, "AI-Open-Project-Dir");
        t.setDaemon(true);
        t.start();
    }

    // ========== 与顶部项目栏共用 ==========

    /** 弹出新建项目表单；校验失败时保留输入重新弹出。取消返回 null。 */
    static Project promptNewProject(Component parent, ProjectManager pm) {
        ProjectFields fields = new ProjectFields();
        JPanel form = new JPanel(new GridBagLayout());
        form.setPreferredSize(new Dimension(460, 280));
        fields.addTo(form);
        while (true) {
            int choice = JOptionPane.showConfirmDialog(parent, form, "新建项目",
                    JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
            if (choice != JOptionPane.OK_OPTION) return null;
            try {
                return pm.create(fields.name(), fields.description(), fields.scope());
            } catch (IOException | IllegalArgumentException e) {
                showError(parent, e.getMessage());
            }
        }
    }

    static void showError(Component parent, String message) {
        JOptionPane.showMessageDialog(parent, plainText(message == null ? "操作失败" : message),
                "提示", JOptionPane.WARNING_MESSAGE);
    }

    static boolean confirm(Component parent, String title, String message) {
        return JOptionPane.showConfirmDialog(parent, plainText(message), title,
                JOptionPane.YES_NO_OPTION, JOptionPane.WARNING_MESSAGE) == JOptionPane.YES_OPTION;
    }

    /** JOptionPane 会把以 &lt;html&gt; 开头的行渲染成 HTML，因此一律用纯文本组件承载。 */
    private static JTextArea plainText(String text) {
        JTextArea area = new JTextArea(text);
        area.setEditable(false);
        area.setFocusable(false);
        area.setOpaque(false);
        area.setBorder(null);
        area.setLineWrap(true);
        area.setFont(UIManager.getFont("Label.font"));
        area.setColumns(36);
        // 先给定宽度，才能算出换行后的高度
        area.setSize(area.getPreferredSize().width, Short.MAX_VALUE);
        return area;
    }

    static String singleLine(String text) {
        return text == null ? "" : text.replaceAll("[\\p{Cntrl}\\u2028\\u2029]+", " ").strip();
    }

    /** 名称/描述/范围三个输入项。 */
    private static final class ProjectFields {
        private final JTextField name = new JTextField();
        private final JTextArea description = new JTextArea(3, 20);
        private final JTextArea scope = new JTextArea(5, 20);
        /** 载入后的文本；与输入框读回的值比较，避免换行归一化造成误判。 */
        private List<String> loaded = List.of("", "", "");

        void addTo(JPanel form) {
            description.setLineWrap(true);
            addRow(form, 0, "名称:", name, 0);
            addRow(form, 1, "描述:", new JScrollPane(description), 0.4);
            JPanel scopePanel = new JPanel(new BorderLayout(0, 2));
            scopePanel.add(new JScrollPane(scope), BorderLayout.CENTER);
            scopePanel.add(new JLabel("每行一个 host，支持 *.example.com；留空不限制"), BorderLayout.SOUTH);
            addRow(form, 2, "目标范围:", scopePanel, 0.6);
        }

        void load(Project p) {
            name.setText(p.name());
            description.setText(p.description());
            description.setCaretPosition(0);
            scope.setText(String.join("\n", p.scope()));
            scope.setCaretPosition(0);
            loaded = snapshot();
        }

        boolean isDirty() {
            return !loaded.equals(snapshot());
        }

        private List<String> snapshot() {
            return List.of(name.getText(), description.getText(), scope.getText());
        }

        String name() {
            return name.getText();
        }

        String description() {
            return description.getText();
        }

        List<String> scope() {
            return scope.getText().lines().map(String::strip).filter(s -> !s.isEmpty()).toList();
        }
    }

    private static final class ProjectTableModel extends AbstractTableModel {
        private static final String[] COLUMNS = {"当前", "名称", "创建时间"};
        private List<Project> rows = List.of();
        private String currentId = "";

        void reload(List<Project> projects, String currentProjectId) {
            rows = List.copyOf(projects);
            currentId = currentProjectId;
            fireTableDataChanged();
        }

        int indexOf(String projectId) {
            for (int i = 0; i < rows.size(); i++) {
                if (rows.get(i).id().equals(projectId)) return i;
            }
            return -1;
        }

        @Override
        public int getRowCount() {
            return rows.size();
        }

        @Override
        public int getColumnCount() {
            return COLUMNS.length;
        }

        @Override
        public String getColumnName(int column) {
            return COLUMNS[column];
        }

        @Override
        public Object getValueAt(int row, int column) {
            Project p = rows.get(row);
            return switch (column) {
                case 0 -> p.id().equals(currentId) ? "●" : "";
                case 1 -> singleLine(p.name());
                default -> p.createdAt() <= 0 ? ""
                        : TIME.format(Instant.ofEpochMilli(p.createdAt()).atZone(ZoneId.systemDefault()));
            };
        }
    }
}
