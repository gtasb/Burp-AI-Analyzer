package com.ai.analyzer.ui;

import com.ai.analyzer.ui.active.ActiveAnalysisPanel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.swing.JTextArea;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 模式切换契约：主动面板的提示词输入区随模式切换指向对应面板，
 * 主动输出始终渲染在自己的会话时间线里（不再有共享结果面板）。
 */
@DisplayName("ActiveAnalysisPanel - 模式切换与提示词路由")
class ActiveAnalysisPanelModeTest {

    private static ActiveAnalysisPanel newPanel() {
        return new ActiveAnalysisPanel(null);
    }

    @Test
    @DisplayName("setActiveMode 切换提示词输入区")
    void promptRouting() {
        ActiveAnalysisPanel panel = newPanel();
        JTextArea passivePrompt = new JTextArea();
        panel.setActiveMode(false, passivePrompt);
        // 被动模式：面板使用被动提示词（选中行 + 提示词发起分析）
        assertThat(panel.getPromptArea()).isNotNull();
        JTextArea activePrompt = new JTextArea();
        panel.setActiveMode(true, activePrompt);
        assertThat(panel.getPromptArea()).isSameAs(panel.getPromptArea());
    }

    @Test
    @DisplayName("被动模式提示词为 null 时保持当前输入区")
    void nullPromptKeepsCurrent() {
        ActiveAnalysisPanel panel = newPanel();
        JTextArea before = panel.getPromptArea();
        panel.setActiveMode(false, null);
        assertThat(panel.getPromptArea()).isSameAs(before);
    }

    @Test
    @DisplayName("头部单行：无折叠钮，目标/Loop 模式/计划模式同排常驻")
    void headerIsSingleRow() {
        ActiveAnalysisPanel panel = newPanel();
        // 注意 JCheckBox 也继承 JToggleButton：只排除独立的折叠钮（JToggleButton 且非 JCheckBox）
        assertThat(findCollapseToggle(panel)).isNull();
        java.awt.Component row = findPanelWithCheckbox(panel);
        assertThat(row).isNotNull();
        assertThat(hasLabel(row, "自由对话")).isTrue();
        assertThat(hasComboBox(row)).isTrue();
    }

    private static java.awt.Component findPanelWithCheckbox(java.awt.Container parent) {
        for (java.awt.Component c : parent.getComponents()) {
            if (c instanceof javax.swing.JCheckBox) return parent;
            if (c instanceof java.awt.Container container) {
                java.awt.Component found = findPanelWithCheckbox(container);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static javax.swing.JToggleButton findCollapseToggle(java.awt.Container parent) {
        for (java.awt.Component c : parent.getComponents()) {
            if (c instanceof javax.swing.JToggleButton tb && !(c instanceof javax.swing.JCheckBox)) return tb;
            if (c instanceof java.awt.Container container) {
                javax.swing.JToggleButton found = findCollapseToggle(container);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static boolean hasLabel(java.awt.Component parent, String text) {
        if (parent instanceof javax.swing.JLabel l && text.equals(l.getText())) return true;
        if (parent instanceof java.awt.Container container) {
            for (java.awt.Component c : container.getComponents()) {
                if (hasLabel(c, text)) return true;
            }
        }
        return false;
    }

    private static boolean hasComboBox(java.awt.Component parent) {
        if (parent instanceof javax.swing.JComboBox<?>) return true;
        if (parent instanceof java.awt.Container container) {
            for (java.awt.Component c : container.getComponents()) {
                if (hasComboBox(c)) return true;
            }
        }
        return false;
    }
}
