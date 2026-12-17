package com.ai.analyzer.agent.organizer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 主动 agent 一轮运行的完整轨迹：按到达顺序记录文本段与每次工具调用（参数 + 输出）。
 *
 * <p>交接给整理 agent 时，旧实现只传最后的文字（截断到 20k），实际发过的请求、拿到的响应、
 * 失败的尝试全部丢失。现在：完整轨迹落盘（{@link #writeTo}），提示词里只放代码生成的
 * {@link #digest 摘要}（全部工具调用一行一条 + 结论段），细节由整理 agent 按需读取文件。
 *
 * <p>事件约定（见 AgentScopeAgentRuntime）：同一次调用会先来一个空参数的 TOOL_START，
 * 参数流完后再来一个带完整参数的 TOOL_START；TOOL_END 没有调用 id，按同名最早未结束的调用配对。
 */
public final class RunTranscript {

    /** 单次工具参数/输出的落盘上限（再大的输出 Harness 自己也会驱逐到磁盘）。 */
    static final int MAX_ARGS_CHARS = 64_000;
    static final int MAX_RESULT_CHARS = 200_000;
    /** 整个轨迹的内存上限，超过后只记工具调用的元信息。 */
    static final int MAX_TOTAL_CHARS = 4_000_000;

    public sealed interface Entry permits Text, ToolCall {
    }

    public static final class Text implements Entry {
        final StringBuilder sb = new StringBuilder();

        public String text() {
            return sb.toString();
        }
    }

    public static final class ToolCall implements Entry {
        final int index;
        final String name;
        String args = "";
        String result;
        int resultLength;
        boolean failed;
        boolean ended;

        ToolCall(int index, String name) {
            this.index = index;
            this.name = name;
        }

        public String name() {
            return name;
        }

        public String args() {
            return args;
        }

        public String result() {
            return result;
        }

        public boolean failed() {
            return failed;
        }

        public boolean ended() {
            return ended;
        }
    }

    private final List<Entry> entries = new ArrayList<>();
    private int toolCount;
    private long totalChars;
    private boolean overflow;

    /** 检查点：用于流式重试时丢弃失败模型调用产生的半截文本/工具条目。 */
    public static final class Mark {
        final int entryCount;
        final int toolCount;
        final long totalChars;
        final boolean overflow;
        final Text lastText;
        final int lastTextLen;

        Mark(int entryCount, int toolCount, long totalChars, boolean overflow, Text lastText, int lastTextLen) {
            this.entryCount = entryCount;
            this.toolCount = toolCount;
            this.totalChars = totalChars;
            this.overflow = overflow;
            this.lastText = lastText;
            this.lastTextLen = lastTextLen;
        }
    }

    public synchronized Mark mark() {
        Text lastText = entries.isEmpty() ? null
                : (entries.get(entries.size() - 1) instanceof Text t ? t : null);
        return new Mark(entries.size(), toolCount, totalChars, overflow,
                lastText, lastText == null ? 0 : lastText.sb.length());
    }

    /** 回滚到 {@link #mark()} 时的状态：只保留检查点之前的条目，配额计数一并恢复。 */
    public synchronized void rollback(Mark mark) {
        if (mark == null) return;
        while (entries.size() > mark.entryCount) {
            entries.remove(entries.size() - 1);
        }
        // 检查点最后一项若是文本，失败尝试的 text(delta) 会直接续写同一个 Text 条目，需截回原长度
        if (mark.lastText != null && mark.lastText.sb.length() > mark.lastTextLen) {
            mark.lastText.sb.setLength(mark.lastTextLen);
        }
        toolCount = mark.toolCount;
        totalChars = mark.totalChars;
        overflow = mark.overflow;
    }

    public synchronized void text(String delta) {
        if (delta == null || delta.isEmpty()) return;
        Text t = entries.isEmpty() || !(entries.get(entries.size() - 1) instanceof Text last) ? null : last;
        if (t == null) {
            t = new Text();
            entries.add(t);
        }
        if (account(delta.length())) {
            t.sb.append(delta);
        }
    }

    public synchronized void toolStart(String name, String args) {
        String n = name == null ? "" : name;
        String a = args == null ? "" : args;
        if (!a.isEmpty()) {
            // 补全参数：同名、尚未结束、参数还空的那一次调用（最近的）
            for (int i = entries.size() - 1; i >= 0; i--) {
                if (entries.get(i) instanceof ToolCall c && !c.ended && c.name.equals(n) && c.args.isEmpty()) {
                    c.args = clip(a, MAX_ARGS_CHARS);
                    return;
                }
            }
        }
        ToolCall c = new ToolCall(++toolCount, n);
        c.args = clip(a, MAX_ARGS_CHARS);
        entries.add(c);
    }

    public synchronized void toolEnd(String name, String result, boolean failed) {
        String n = name == null ? "" : name;
        ToolCall target = null;
        for (Entry e : entries) {
            if (e instanceof ToolCall c && !c.ended && c.name.equals(n)) {
                target = c;
                break;
            }
        }
        if (target == null) {
            // 没见到开始事件（例如框架只发了结束）：补一条
            target = new ToolCall(++toolCount, n);
            entries.add(target);
        }
        target.ended = true;
        target.failed = failed;
        String r = result == null ? "" : result;
        target.resultLength = r.length();
        target.result = account(Math.min(r.length(), MAX_RESULT_CHARS)) ? clip(r, MAX_RESULT_CHARS) : null;
    }

    private boolean account(int chars) {
        if (totalChars + chars > MAX_TOTAL_CHARS) {
            overflow = true;
            return false;
        }
        totalChars += chars;
        return true;
    }

    public synchronized int toolCount() {
        return toolCount;
    }

    public synchronized List<ToolCall> toolCalls() {
        List<ToolCall> out = new ArrayList<>();
        for (Entry e : entries) {
            if (e instanceof ToolCall c) out.add(c);
        }
        return out;
    }

    /** 所有文字拼接（等价于旧的 response）。 */
    public synchronized String fullText() {
        StringBuilder sb = new StringBuilder();
        for (Entry e : entries) {
            if (e instanceof Text t) sb.append(t.sb);
        }
        return sb.toString();
    }

    /** 最后一次工具调用之后的文字：本轮的结论段。 */
    public synchronized String conclusion() {
        StringBuilder sb = new StringBuilder();
        for (int i = entries.size() - 1; i >= 0; i--) {
            if (entries.get(i) instanceof Text t) {
                sb.insert(0, t.sb);
            } else {
                break;
            }
        }
        return sb.toString().strip();
    }

    /**
     * 给整理 agent 的提示词摘要：工具时间线（每次调用一行，不省略任何一次）、中途文字的压缩版、
     * 完整结论段。budget 是大致字符上限；超出时优先保留时间线和结论，压缩中途文字。
     */
    public synchronized String digest(int budget) {
        String conclusion = conclusion();
        StringBuilder timeline = new StringBuilder();
        List<ToolCall> calls = toolCalls();
        // 每行的参数/输出预览按调用次数缩放，保证时间线放得下每一次调用
        int timelineShare = Math.max(4_000, budget / 2);
        int perLine = Math.max(24, Math.min(260, (timelineShare / Math.max(1, calls.size()) - 50) / 2));
        for (ToolCall c : calls) {
            timeline.append("#").append(c.index).append(' ').append(c.name);
            String args = oneLine(c.args);
            if (!args.isEmpty()) timeline.append(' ').append(clip(args, perLine));
            timeline.append(" → ");
            if (!c.ended) {
                timeline.append("未结束");
            } else {
                timeline.append(c.failed ? "失败" : "成功").append("，输出 ").append(c.resultLength).append(" 字符");
                String head = c.result == null ? "" : oneLine(c.result);
                if (!head.isEmpty()) timeline.append("：").append(clip(head, perLine));
            }
            timeline.append('\n');
        }

        // 中途文字（工具调用之间的分析）：按剩余预算压缩
        StringBuilder middle = new StringBuilder();
        int idx = 0;
        int lastTool = -1;
        for (int i = 0; i < entries.size(); i++) {
            if (entries.get(i) instanceof ToolCall) lastTool = i;
        }
        for (Entry e : entries) {
            if (idx++ >= lastTool) break;
            if (e instanceof Text t) {
                String s = t.sb.toString().strip();
                if (!s.isEmpty()) middle.append(s).append("\n---\n");
            }
        }

        String tl = timeline.toString();
        // 时间线优先：只有调用多到每行都压到最短仍超预算时才截中间（数千次调用的极端情况）
        if (tl.length() > budget) tl = headTail(tl, budget);
        int conclusionBudget = Math.max(4_000, budget - tl.length());
        String conc = conclusion.length() > conclusionBudget ? headTail(conclusion, conclusionBudget) : conclusion;
        int middleBudget = Math.max(1_000, budget - conc.length() - tl.length());
        String mid = middle.length() > middleBudget ? headTail(middle.toString(), middleBudget) : middle.toString();

        StringBuilder out = new StringBuilder();
        out.append("工具调用 ").append(calls.size()).append(" 次").append(overflow ? "（轨迹过大，部分输出未保留）" : "").append('\n');
        if (!tl.isEmpty()) out.append(tl);
        if (!mid.isBlank()) out.append("\n〔过程中的分析〕\n").append(mid.strip()).append('\n');
        out.append("\n〔结论段（最后一次工具调用之后）〕\n").append(conc.isEmpty() ? "（无）" : conc).append('\n');
        return out.toString();
    }

    /** 完整轨迹写成 Markdown；按行号可读。 */
    public synchronized void writeTo(Path file, String header) throws IOException {
        StringBuilder sb = new StringBuilder();
        if (header != null && !header.isBlank()) sb.append(header.strip()).append("\n\n");
        for (Entry e : entries) {
            if (e instanceof Text t) {
                String s = t.sb.toString().strip();
                if (!s.isEmpty()) sb.append(s).append("\n\n");
            } else if (e instanceof ToolCall c) {
                sb.append("### 工具 #").append(c.index).append(' ').append(c.name)
                        .append(c.ended ? (c.failed ? "（失败）" : "（成功）") : "（未结束）").append('\n');
                if (!c.args.isEmpty()) sb.append("参数:\n").append(fence(c.args)).append('\n');
                if (c.ended) {
                    if (c.result == null) {
                        sb.append("输出: ").append(c.resultLength).append(" 字符（超出轨迹上限未保留）\n");
                    } else {
                        sb.append("输出（").append(c.resultLength).append(" 字符")
                                .append(c.resultLength > c.result.length() ? "，已截断" : "").append("）:\n")
                                .append(fence(c.result)).append('\n');
                    }
                }
                sb.append('\n');
            }
        }
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
        Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    private static String fence(String s) {
        String f = "```";
        while (s.contains(f)) f += "`";
        return f + "\n" + s + (s.endsWith("\n") ? "" : "\n") + f;
    }

    private static String oneLine(String s) {
        return s == null ? "" : s.replaceAll("\\s+", " ").strip();
    }

    static String clip(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…（共 " + s.length() + " 字符）";
    }

    static String headTail(String s, int max) {
        if (s.length() <= max) return s;
        int head = (int) (max * 0.4);
        int tail = Math.max(0, max - head - 40);
        return s.substring(0, head) + "\n…（中间省略 " + (s.length() - head - tail) + " 字符，见交接文件）…\n"
                + s.substring(s.length() - tail);
    }
}
