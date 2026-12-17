package com.ai.analyzer.ui.active;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.swing.*;
import java.awt.*;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ChatTimeline - 流式重试检查点回滚")
class ChatTimelineRetryRollbackTest {

    private static List<Component> flowOf(ChatTimeline.AssistantBlock block) {
        try {
            java.lang.reflect.Field f = ChatTimeline.AssistantBlock.class.getDeclaredField("flow");
            f.setAccessible(true);
            JPanel flow = (JPanel) f.get(block);
            List<Component> out = new ArrayList<>();
            for (Component c : flow.getComponents()) out.add(c);
            return out;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @Test
    @DisplayName("失败尝试的半截正文与工具行被回滚，已完成的工具往返保留")
    void rollbackDropsFailedAttemptAndKeepsCompletedSteps() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            ChatTimeline timeline = new ChatTimeline();
            ChatTimeline.AssistantBlock block = timeline.startAssistant("主动分析");
            try {
                block.append("已完成的结论A");
                block.addTool("execute", "{\"cmd\":\"a\"}", true);
                block.addTool("execute", "", false, false);
                block.append("部分输出前");
                block.setThinking("思考：旧思考");

                block.checkpointAttempt();
                // 失败的模型调用：继续往当前文本段追加 + 新增半截工具行（同名 execute 不得复用已完成行）
                block.append("失败片段XYZ");
                block.addTool("execute", "{\"partial\":", true);
                block.addTool("write_file", "", true);
                block.setThinking("思考：失败思考");
                assertThat(flowOf(block)).hasSize(7);

                block.rollbackAttempt();

                assertThat(flowOf(block)).hasSize(3);
                assertThat(block.text()).isEqualTo("已完成的结论A部分输出前");
                String dumped = timeline.dumpText();
                assertThat(dumped)
                        .doesNotContain("失败片段XYZ")
                        .doesNotContain("write_file")
                        .doesNotContain("partial")
                        .doesNotContain("失败思考")
                        .contains("{\"cmd\":\"a\"}")
                        .contains("旧思考");

                // 重试成功：从回滚后的干净状态继续追加
                block.append("重试成功");
                assertThat(block.text()).isEqualTo("已完成的结论A部分输出前重试成功");
            } finally {
                block.finish();
            }
            assertThat(timeline.dumpText()).contains("重试成功").doesNotContain("失败片段XYZ");
        });
    }

    @Test
    @DisplayName("连续同名工具调用在完成后不复用旧行（重试后不会改坏已完成工具行）")
    void consecutiveSameToolCallsCreateSeparateRows() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            ChatTimeline timeline = new ChatTimeline();
            ChatTimeline.AssistantBlock block = timeline.startAssistant("主动分析");
            try {
                block.addTool("execute", "{\"cmd\":\"first\"}", true);
                block.addTool("execute", "", false, false);
                block.addTool("execute", "{\"cmd\":\"second\"}", true);
                block.addTool("execute", "", false, false);
                assertThat(flowOf(block).stream()
                        .filter(c -> c.getClass().getSimpleName().equals("ToolRow")).count()).isEqualTo(2);
                String dumped = timeline.dumpText();
                assertThat(dumped).contains("{\"cmd\":\"first\"}").contains("{\"cmd\":\"second\"}");
            } finally {
                block.finish();
            }
        });
    }

    @Test
    @DisplayName("重试提示按时间顺序插在流内，并在恢复输出后自动移除")
    void retryNoticeInFlowAndDismissedOnResume() throws Exception {
        final ChatTimeline[] tl = new ChatTimeline[1];
        final ChatTimeline.AssistantBlock[] bl = new ChatTimeline.AssistantBlock[1];
        SwingUtilities.invokeAndWait(() -> {
            tl[0] = new ChatTimeline();
            bl[0] = tl[0].startAssistant("主动分析");
            bl[0].append("第一段结论");
            bl[0].addTool("execute", "{\"cmd\":\"a\"}", true);
            bl[0].addTool("execute", "", false, false);
            bl[0].checkpointAttempt();
            bl[0].append("失败尝试半截");
            bl[0].addTool("write_file", "{\"p\":\"x\"}", true);
            bl[0].rollbackAttempt();
            bl[0].addRetryNotice("连接中断，正在自动重试：第 1/4 次自动重试");
            assertThat(flowOf(bl[0]).stream()
                    .anyMatch(c -> c instanceof JLabel l && l.getText().contains("连接中断"))).isTrue();
        });
        Thread.sleep(120);
        SwingUtilities.invokeAndWait(() -> bl[0].append("重试恢复后的正文"));
        Thread.sleep(160);
        SwingUtilities.invokeAndWait(() -> {
            assertThat(flowOf(bl[0]).stream()
                    .noneMatch(c -> c instanceof JLabel l && l.getText().contains("连接中断")))
                    .as("恢复输出后重试提示必须消失").isTrue();
            bl[0].finish();
            assertThat(tl[0].dumpText())
                    .contains("第一段结论")
                    .contains("重试恢复后的正文")
                    .doesNotContain("失败尝试半截");
        });
    }

    @Test
    @DisplayName("重试提示后若再次失败回滚，仍只移除本次尝试新增内容")
    void rollbackAfterNoticeDismissedStaysAccurate() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            ChatTimeline timeline = new ChatTimeline();
            ChatTimeline.AssistantBlock block = timeline.startAssistant("主动分析");
            try {
                block.append("A");
                block.addRetryNotice("连接中断，正在自动重试：第 1/4 次自动重试");
                block.checkpointAttempt();
                // 恢复后先产出文本（提示被移除），随后用新工具行模拟同一尝试内后续输出
                block.append("B");
                block.addTool("execute", "{\"x\":\"1\"}", true);
                block.rollbackAttempt();
                // 回滚到检查点：B 与工具行都应消失，A 保留，提示已在恢复时移除
                assertThat(block.text()).isEqualTo("A");
                assertThat(flowOf(block).stream()
                        .noneMatch(c -> c instanceof JLabel l && l.getText().contains("连接中断"))).isTrue();
                assertThat(flowOf(block).stream()
                        .noneMatch(c -> c.getClass().getSimpleName().equals("ToolRow"))).isTrue();
            } finally {
                block.finish();
            }
        });
    }

    @Test
    @DisplayName("无检查点时 rollback 为安全空操作")
    void rollbackWithoutCheckpointIsNoop() throws Exception {
        SwingUtilities.invokeAndWait(() -> {
            ChatTimeline timeline = new ChatTimeline();
            ChatTimeline.AssistantBlock block = timeline.startAssistant("主动分析");
            try {
                block.append("正文");
                block.rollbackAttempt();
                assertThat(block.text()).isEqualTo("正文");
            } finally {
                block.finish();
            }
        });
    }
}
