package com.ai.analyzer.agent.organizer;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("RunTranscript - 流式重试检查点回滚")
class RunTranscriptRollbackTest {

    @Test
    @DisplayName("rollback 丢弃失败尝试新增的文本与半截工具调用，保留检查点之前内容")
    void rollbackKeepsCheckpointAndDropsFailedAttempt() {
        RunTranscript t = new RunTranscript();
        t.text("之前结论");
        t.toolStart("execute", "{\"command\":\"dir\"}");
        t.toolEnd("execute", "ok", false);
        RunTranscript.Mark mark = t.mark();

        // 失败尝试：半截正文 + 半截工具调用
        t.text("失败尝试的半截输出");
        t.toolStart("write_file", "");
        t.toolStart("write_file", "{\"path\":\"a.txt\"}");

        t.rollback(mark);

        assertThat(t.fullText()).isEqualTo("之前结论");
        assertThat(t.toolCount()).isEqualTo(1);
        assertThat(t.toolCalls()).hasSize(1);
        assertThat(t.toolCalls().get(0).name()).isEqualTo("execute");
        assertThat(t.digest(10_000)).doesNotContain("失败尝试的半截输出").doesNotContain("write_file");

        // 回滚后继续追加成功尝试内容
        t.text("重试后的结论");
        assertThat(t.fullText()).isEqualTo("之前结论重试后的结论");
        assertThat(t.conclusion()).isEqualTo("重试后的结论");
    }

    @Test
    @DisplayName("rollback 截回检查点末尾文本条目内被续写的失败尝试文本")
    void rollbackTruncatesMergedTrailingTextEntry() {
        RunTranscript t = new RunTranscript();
        t.text("上一阶段文字");
        RunTranscript.Mark mark = t.mark();
        t.text("失败尝试续写");
        t.rollback(mark);
        assertThat(t.fullText()).isEqualTo("上一阶段文字");
        t.text("成功续写");
        assertThat(t.fullText()).isEqualTo("上一阶段文字成功续写");
    }

    @Test
    @DisplayName("回滚到初始检查点恢复计数与溢出标记")
    void rollbackToInitialMarkRestoresCounters() {
        RunTranscript t = new RunTranscript();
        RunTranscript.Mark initial = t.mark();
        t.text("临时文本");
        t.toolStart("echo", "{}");
        t.toolEnd("echo", "ok", false);
        t.rollback(initial);

        assertThat(t.fullText()).isEmpty();
        assertThat(t.toolCount()).isZero();
        assertThat(t.toolCalls()).isEmpty();
        assertThat(t.digest(10_000)).doesNotContain("echo");
        // null 检查点安全忽略
        t.rollback(null);
        assertThat(t.toolCount()).isZero();
    }
}
