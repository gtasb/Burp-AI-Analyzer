package com.ai.analyzer.util;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.swing.JTable;
import javax.swing.JTextPane;
import javax.swing.text.Element;
import javax.swing.text.StyleConstants;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 渗透测试场景下 payload 往往就是 HTML / 代码片段：渲染器不能静默吞掉任何内容，也不能把它当 HTML 解释。
 */
@DisplayName("MarkdownRenderer - 字面内容不丢失")
class MarkdownRendererLiteralContentTest {

    private static String render(String md) {
        JTextPane pane = new JTextPane();
        MarkdownRenderer.appendMarkdown(pane, md);
        return pane.getText();
    }

    @Test
    @DisplayName("HTML 块按字面显示")
    void htmlBlockIsLiteral() {
        String text = render("前文\n\n<script>alert(1)</script>\n\n后文");
        assertThat(text).contains("<script>alert(1)</script>").contains("前文").contains("后文");
    }

    @Test
    @DisplayName("内联 HTML 按字面显示")
    void htmlInlineIsLiteral() {
        String text = render("inline <img src=x onerror=alert(1)> here");
        assertThat(text).contains("inline <img src=x onerror=alert(1)> here");
    }

    @Test
    @DisplayName("表格单元格中的内联代码不丢失")
    void tableCellInlineCode() {
        JTextPane pane = new JTextPane();
        MarkdownRenderer.appendMarkdown(pane, "| 参数 | payload |\n| --- | --- |\n| `id` | `' OR 1=1--` |\n");
        List<JTable> tables = tables(pane);
        assertThat(tables).hasSize(1);
        assertThat(tables.get(0).getValueAt(0, 0)).isEqualTo("id");
        assertThat(tables.get(0).getValueAt(0, 1)).isEqualTo("' OR 1=1--");
    }

    @Test
    @DisplayName("图片显示 alt 与 url，括号配对")
    void imageAltAndUrl() {
        String text = render("看图 ![alt text](http://x/y.png) 结束");
        assertThat(text).contains("![alt text](http://x/y.png)").contains("结束");
    }

    @Test
    @DisplayName("列表项内的引用 / HTML 块 / 表格不丢失")
    void listItemChildren() {
        String md = "- 第一项\n\n  > 引用里的 payload ../../etc/passwd\n\n"
                + "- 第二项\n\n  <div onmouseover=x>hi</div>\n\n"
                + "- 第三项\n\n  | a | b |\n  | --- | --- |\n  | `1` | 2 |\n";
        JTextPane pane = new JTextPane();
        MarkdownRenderer.appendMarkdown(pane, md);
        String text = pane.getText();
        assertThat(text).contains("引用里的 payload ../../etc/passwd");
        assertThat(text).contains("<div onmouseover=x>hi</div>");
        assertThat(text).contains("第三项");
        List<JTable> tables = tables(pane);
        assertThat(tables).hasSize(1);
        assertThat(tables.get(0).getValueAt(0, 0)).isEqualTo("1");
    }

    @Test
    @DisplayName("流式渲染同样保留字面 HTML")
    void streamingKeepsLiteral() {
        JTextPane pane = new JTextPane();
        String full = "结果：\n\n<script>alert(1)</script>\n\n以及 <img src=x onerror=alert(1)> 结尾";
        StringBuilder acc = new StringBuilder();
        for (int i = 0; i < full.length(); i += 7) {
            acc.append(full, i, Math.min(full.length(), i + 7));
            MarkdownRenderer.appendMarkdownStreaming(pane, acc.toString(), 0);
        }
        assertThat(pane.getText()).contains("<script>alert(1)</script>")
                .contains("<img src=x onerror=alert(1)>").contains("结尾");
    }

    private static List<JTable> tables(JTextPane pane) {
        List<JTable> out = new ArrayList<>();
        collect(pane.getStyledDocument().getDefaultRootElement(), out);
        return out;
    }

    private static void collect(Element e, List<JTable> out) {
        java.awt.Component c = StyleConstants.getComponent(e.getAttributes());
        if (c != null) find(c, out);
        for (int i = 0; i < e.getElementCount(); i++) collect(e.getElement(i), out);
    }

    private static void find(java.awt.Component c, List<JTable> out) {
        if (c instanceof JTable t && !out.contains(t)) out.add(t);
        if (c instanceof java.awt.Container ct) {
            for (java.awt.Component k : ct.getComponents()) find(k, out);
        }
    }
}
