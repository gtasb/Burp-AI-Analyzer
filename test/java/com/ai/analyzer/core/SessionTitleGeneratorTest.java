package com.ai.analyzer.core;

import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ThinkingBlock;
import io.agentscope.core.model.ChatResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SessionTitleGeneratorTest {

    @Test
    @DisplayName("标题清洗：去引号/前缀/句号/换行，空白返回 null")
    void sanitizeTitles() {
        assertThat(SessionTitleGenerator.sanitize("  登录接口加密绕过。 ")).isEqualTo("登录接口加密绕过");
        assertThat(SessionTitleGenerator.sanitize("“IDOR 与越权访问”")).isEqualTo("IDOR 与越权访问");
        assertThat(SessionTitleGenerator.sanitize("标题：验证码爆破")).isEqualTo("验证码爆破");
        assertThat(SessionTitleGenerator.sanitize("第一行\n第二行")).isEqualTo("第一行 第二行");
        assertThat(SessionTitleGenerator.sanitize("   ")).isNull();
        assertThat(SessionTitleGenerator.sanitize(null)).isNull();
    }

    @Test
    @DisplayName("标题清洗：超长截断到 40 字内")
    void sanitizeTruncates() {
        String longTitle = "漏洞".repeat(60);
        String out = SessionTitleGenerator.sanitize(longTitle);
        assertThat(out).isNotNull();
        assertThat(out.length()).isLessThanOrEqualTo(40);
    }

    @Test
    @DisplayName("流式标题：累积各块 TextBlock 增量，忽略 ThinkingBlock 与空的收尾帧")
    void accumulatesStreamedTextChunks() {
        StringBuilder sb = new StringBuilder();
        SessionTitleGenerator.appendText(sb, ChatResponse.builder()
                .content(List.of(ThinkingBlock.builder().thinking("内部推理").build())).build());
        SessionTitleGenerator.appendText(sb, ChatResponse.builder()
                .content(List.of(TextBlock.builder().text("执行").build())).build());
        SessionTitleGenerator.appendText(sb, ChatResponse.builder()
                .content(List.of(TextBlock.builder().text(" dir 并总结").build())).build());
        SessionTitleGenerator.appendText(sb, ChatResponse.builder().finishReason("stop").build());
        assertThat(SessionTitleGenerator.sanitize(sb.toString())).isEqualTo("执行 dir 并总结");
    }
}
