package com.ai.analyzer.agent.runtime;

import io.agentscope.core.tool.Toolkit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 被动扫描运行时（每次 chat 新建裸 ReActAgent）同样具备流式中途失败的自动重试兜底。
 */
@DisplayName("流式中途失败自动重试（passive ReActAgent）")
class StreamRetryPassiveTest {

    @Test
    @DisplayName("工具调用后中途超时：同一次 chat 内自动重试并保留工具历史")
    void passiveRuntimeRetriesMidStreamTimeout() throws Exception {
        StreamRetryRecoveryTest.ScriptedTransport tr = new StreamRetryRecoveryTest.ScriptedTransport()
                .script(req -> Flux.just(StreamRetryRecoveryTest.toolCallChunk("call_1", "echo", "{\"x\":\"p\"}")))
                .script(req -> StreamRetryRecoveryTest.timeoutAfter("partial-"))
                .script(req -> Flux.just(
                        StreamRetryRecoveryTest.textChunk("passive-final"),
                        StreamRetryRecoveryTest.finishChunk("stop")));
        Toolkit toolkit = new Toolkit();
        StreamRetryRecoveryTest.CountingEchoTool echo = new StreamRetryRecoveryTest.CountingEchoTool();
        toolkit.registerTool(echo);
        ReActAgentRuntime rt = ReActAgentRuntime.builder()
                .agentName("passive-retry-test")
                .model(StreamRetryRecoveryTest.model(tr))
                .toolkit(toolkit)
                .systemPrompt("You are a passive test agent.")
                .maxIters(6)
                .streamMaxRetries(3)
                .streamRetryBackoffMs(1, 5)
                .build();
        StreamRetryRecoveryTest.Collector c = new StreamRetryRecoveryTest.Collector();
        try {
            StreamSession session = rt.chat("scan me", "passive-sess-1", c);
            session.awaitCompletion();

            assertThat(c.errors).isEmpty();
            assertThat(c.ofType(RuntimeEventType.ERROR)).isEmpty();
            assertThat(c.ofType(RuntimeEventType.RETRYING)).hasSize(1);
            assertThat(c.ofType(RuntimeEventType.MODEL_START)).hasSize(3);
            assertThat(c.ofType(RuntimeEventType.TOOL_END)).hasSize(1);
            assertThat(echo.calls.get()).isEqualTo(1);
            assertThat(tr.bodies).hasSize(3);
            assertThat(tr.bodies.get(2))
                    .contains("echo")
                    .contains("ok:p")
                    .doesNotContain("partial-");
        } finally {
            rt.shutdown();
        }
    }
}
