package com.ai.analyzer.ui;

import com.ai.analyzer.project.Project;
import com.ai.analyzer.project.ProjectManager;

import javax.swing.*;
import java.awt.*;
import java.util.function.Consumer;

/**
 * 顶部项目切换栏：当前项目下拉 + 新建 + 范围提示。切换本身交给宿主（需先收尾正在运行的 agent）。
 */
public class ProjectBar extends JPanel {
    private final ProjectManager pm;
    private final Consumer<String> switcher;
    private final JComboBox<Project> combo = new JComboBox<>();
    private final JLabel scopeLabel = new JLabel();
    private final JButton newButton = new JButton("新建项目");
    private final Consumer<ProjectManager.Change> listener = c -> SwingUtilities.invokeLater(this::refresh);
    private boolean updating;

    public ProjectBar(ProjectManager pm, Consumer<String> switcher) {
        this.pm = pm;
        this.switcher = switcher;
        setLayout(new FlowLayout(FlowLayout.LEFT, 6, 2));
        combo.putClientProperty("html.disable", Boolean.TRUE);
        scopeLabel.putClientProperty("html.disable", Boolean.TRUE);
        combo.setPrototypeDisplayValue(new Project("x", "项目名称占位符占位符占位", "", null, 0, 0));
        combo.setRenderer(new DefaultListCellRenderer() {
            {
                putClientProperty("html.disable", Boolean.TRUE);
            }

            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index,
                                                          boolean selected, boolean focus) {
                String text = value instanceof Project p ? ProjectManagePanel.singleLine(p.name()) : "";
                return super.getListCellRendererComponent(list, text.isEmpty() ? " " : text, index, selected, focus);
            }
        });
        // 下拉收起后才提交，键盘上下浏览不会逐个切换
        combo.addActionListener(e -> {
            if (!updating && !combo.isPopupVisible()) commit();
        });
        combo.addPopupMenuListener(new javax.swing.event.PopupMenuListener() {
            @Override
            public void popupMenuWillBecomeVisible(javax.swing.event.PopupMenuEvent e) {
            }

            @Override
            public void popupMenuWillBecomeInvisible(javax.swing.event.PopupMenuEvent e) {
                SwingUtilities.invokeLater(ProjectBar.this::commit);
            }

            @Override
            public void popupMenuCanceled(javax.swing.event.PopupMenuEvent e) {
            }
        });
        newButton.addActionListener(e -> {
            Project p = ProjectManagePanel.promptNewProject(this, pm);
            if (p != null) switcher.accept(p.id());
        });
        add(new JLabel("项目:"));
        add(combo);
        add(newButton);
        add(scopeLabel);
        pm.addListener(listener);
        refresh();
    }

    /** 切换进行中时禁用，避免重复触发。 */
    public void setSwitching(boolean switching) {
        combo.setEnabled(!switching);
        newButton.setEnabled(!switching);
        if (switching) scopeLabel.setText("正在切换项目…");
        else refresh();
    }

    public void dispose() {
        pm.removeListener(listener);
    }

    private void commit() {
        if (updating) return;
        Object selected = combo.getSelectedItem();
        if (selected instanceof Project p && !p.id().equals(pm.current().id())) {
            switcher.accept(p.id());
        }
    }

    private void refresh() {
        updating = true;
        try {
            Project current = pm.current().project();
            DefaultComboBoxModel<Project> model = new DefaultComboBoxModel<>();
            Project toSelect = null;
            for (Project p : pm.list()) {
                model.addElement(p);
                if (p.id().equals(current.id())) toSelect = p;
            }
            model.setSelectedItem(toSelect);
            combo.setModel(model);
            scopeLabel.setText(current.scope().isEmpty() ? "目标范围：不限"
                    : "目标范围：" + ProjectManagePanel.singleLine(String.join(", ", current.scope())));
        } finally {
            updating = false;
        }
    }
}
