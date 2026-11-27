package com.ai.analyzer.agent.organizer;

import com.ai.analyzer.core.AgentApiClient;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Loop 模式的跨轮台账：由代码记录每轮整理的结论，渲染进下一轮提示词。
 *
 * <p>整理 agent 的会话靠 Harness 的摘要式压缩控制长度，摘要可能丢细节；台账不经过模型，
 * 是循环状态的权威来源。渲染时最近 {@link #DETAILED} 轮写全，更早的轮次压成一行，
 * 超过 {@link #MAX_ENTRIES} 轮后最早的只保留计数，因此提示词长度有上界。
 */
final class LoopLedger {

    static final int DETAILED = 8;
    static final int MAX_ENTRIES = 60;
    private static final int DETAIL_CHARS = 400;
    private static final int BRIEF_CHARS = 120;

    record Entry(int round, String target, int toolCalls, String outcome,
                 String instruction, String gaps, String handoff) {
    }

    private final List<Entry> entries = new ArrayList<>();
    private int dropped;

    synchronized void clear() {
        entries.clear();
        dropped = 0;
    }

    synchronized void record(int round, AgentApiClient.CompletedRun run, OrganizerTool.Decision decision,
                             Path handoff, String outcome) {
        String target = run.hasRequest() ? (run.method() + " " + run.url()) : "自由对话";
        int calls = run.transcript() != null ? run.transcript().toolCount() : -1;
        entries.add(new Entry(round, target, calls, outcome,
                decision == null ? "" : oneLine(decision.instruction()),
                decision == null ? "" : oneLine(decision.gaps()),
                handoff == null ? null : handoff.getFileName().toString()));
        while (entries.size() > MAX_ENTRIES) {
            entries.remove(0);
            dropped++;
        }
    }

    synchronized int size() {
        return entries.size();
    }

    synchronized String render() {
        if (entries.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        if (dropped > 0) {
            sb.append("（更早的 ").append(dropped).append(" 轮已归档，未列出）\n");
        }
        int detailedFrom = Math.max(0, entries.size() - DETAILED);
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            boolean full = i >= detailedFrom;
            int max = full ? DETAIL_CHARS : BRIEF_CHARS;
            sb.append("- 第 ").append(e.round()).append(" 轮 | ").append(clip(e.target(), 160))
                    .append(" | 工具 ").append(e.toolCalls() < 0 ? "?" : e.toolCalls()).append(" 次 | ")
                    .append(e.outcome());
            if (!e.instruction().isEmpty()) sb.append("\n  指令: ").append(clip(e.instruction(), max));
            if (!e.gaps().isEmpty()) sb.append("\n  未覆盖: ").append(clip(e.gaps(), max));
            if (full && e.handoff() != null) sb.append("\n  轨迹: ").append(e.handoff());
            sb.append('\n');
        }
        return sb.toString();
    }

    private static String oneLine(String s) {
        return s == null ? "" : s.replaceAll("\\s+", " ").strip();
    }

    private static String clip(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
