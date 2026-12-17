package com.ai.analyzer.core;

import com.ai.analyzer.agent.organizer.RunTranscript;
import com.ai.analyzer.agent.runtime.AgentScopeAgentRuntime;
import com.google.gson.Gson;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.transport.HttpRequest;
import io.agentscope.core.model.transport.HttpResponse;
import io.agentscope.core.model.transport.HttpTransport;
import io.agentscope.core.model.transport.HttpTransportException;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.lang.reflect.Field;
import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 端到端（AgentApiClient + 真实 AgentScopeAgentRuntime + 脚本化传输层）：
 * 流式中途超时自动重试后，CompletedRun 的 response / transcript 只剩最终成功输出，
 * 失败尝试的半截文本与半截工具调用被检查点回滚，模型行为事件按序发出 ATTEMPT_START/RETRYING。
 */
@DisplayName("AgentApiClient - 流式重试回滚与交接信息")
class StreamRetryClientRollbackTest {

    static final Gson GSON = new Gson();

    public static final class EchoTool {
        final AtomicInteger calls = new AtomicInteger();

        @Tool(name = "echo", description = "echo back")
        public String echo(@ToolParam(name = "x", description = "any", required = false) String x) {
            calls.incrementAndGet();
            return "ok:" + x;
        }
    }

    static final class ScriptedTransport implements HttpTransport {
        final List<String> bodies = new CopyOnWriteArrayList<>();
        final Queue<Function<HttpRequest, Flux<String>>> scripts = new ConcurrentLinkedQueue<>();

        ScriptedTransport script(Function<HttpRequest, Flux<String>> f) {
            scripts.add(f);
            return this;
        }

        @Override
        public HttpResponse execute(HttpRequest request) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void close() {
        }

        @Override
        public Flux<String> stream(HttpRequest request) {
            bodies.add(request.getBody() == null ? "" : request.getBody());
            Function<HttpRequest, Flux<String>> f = scripts.poll();
            return f == null ? Flux.just(textChunk("UNEXPECTED"), finishChunk()) : f.apply(request);
        }
    }

    static String textChunk(String text) {
        return "{\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\","
                + "\"choices\":[{\"index\":0,\"delta\":{\"content\":" + GSON.toJson(text)
                + "},\"finish_reason\":null}]}";
    }

    static String toolCallChunk(String id, String name, String args) {
        return "{\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\","
                + "\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"" + id
                + "\",\"type\":\"function\",\"function\":{\"name\":\"" + name + "\",\"arguments\":"
                + GSON.toJson(args) + "}}]},\"finish_reason\":\"tool_calls\"}]}";
    }

    static String finishChunk() {
        return "{\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\","
                + "\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}";
    }

    static Flux<String> timeoutAfter(String partial) {
        return Flux.concat(
                Flux.just(textChunk(partial)),
                Flux.error(new HttpTransportException("SSE stream read failed: timeout",
                        new SocketTimeoutException("timeout"))));
    }

    @Test
    @DisplayName("超时重试成功后 CompletedRun/transcript 只含最终结果，行为流包含 ATTEMPT_START→RETRYING")
    void clientRollsBackFailedAttemptAndRecordsCleanCompletedRun() throws Exception {
        ScriptedTransport tr = new ScriptedTransport()
                .script(req -> Flux.just(toolCallChunk("call_1", "echo", "{\"x\":\"1\"}")))
                .script(req -> timeoutAfter("半截正文"))
                .script(req -> Flux.just(textChunk("最终结论"), finishChunk()));
        Toolkit toolkit = new Toolkit();
        EchoTool echo = new EchoTool();
        toolkit.registerTool(echo);
        java.nio.file.Path tmp = Files.createTempDirectory("client-retry-");
        GenerateOptions opts = GenerateOptions.builder()
                .temperature(0.7)
                .executionConfig(ExecutionConfig.builder().maxAttempts(1).build())
                .build();
        Model model = OpenAIChatModel.builder()
                .apiKey("sk-test").baseUrl("http://127.0.0.1:9/v1").modelName("gpt-test")
                .stream(true).generateOptions(opts).httpTransport(tr).build();
        AgentScopeAgentRuntime runtime = AgentScopeAgentRuntime.builder()
                .model(model)
                .toolkit(toolkit)
                .workspacePath(tmp.resolve("ws"))
                .systemPrompt("You are a test agent.")
                .maxIters(8)
                .stateStoreDir(tmp.resolve("state"))
                .disableMemoryHooks()
                .streamMaxRetries(2)
                .streamRetryBackoffMs(1, 5)
                .build();
        AgentApiClient client = new AgentApiClient();
        Field rtField = AgentApiClient.class.getDeclaredField("agentScopeRuntime");
        rtField.setAccessible(true);
        rtField.set(client, runtime);

        List<String> behaviors = new CopyOnWriteArrayList<>();
        java.util.function.Consumer<String> behaviorConsumer = behaviors::add;
        client.addModelBehaviorConsumer(behaviorConsumer);
        StringBuilder streamed = new StringBuilder();
        try {
            boolean completed = client.analyzeRequestStream("", "测试流式重试", streamed::append, -1, null);
            assertThat(completed).isTrue();
            assertThat(echo.calls.get()).as("工具只执行一次").isEqualTo(1);

            AgentApiClient.CompletedRun run = client.getLastCompletedRun();
            assertThat(run).isNotNull();
            assertThat(run.response()).isEqualTo("最终结论");
            RunTranscript transcript = run.transcript();
            assertThat(transcript).isNotNull();
            assertThat(transcript.fullText()).isEqualTo("最终结论");
            assertThat(transcript.toolCalls()).hasSize(1);
            assertThat(transcript.toolCalls().get(0).name()).isEqualTo("echo");
            assertThat(transcript.toolCalls().get(0).result()).contains("ok:1");

            // 行为流：3 次模型调用 = 3 个 ATTEMPT_START，中间 1 个 RETRYING；失败尝试的半截文本已从 response 回滚
            long attemptStarts = behaviors.stream().filter(b -> b.startsWith("ATTEMPT_START")).count();
            long retrying = behaviors.stream().filter(b -> b.startsWith("RETRYING|")).count();
            assertThat(attemptStarts).isEqualTo(3);
            assertThat(retrying).isEqualTo(1);
            int retryIdx = -1;
            for (int i = 0; i < behaviors.size(); i++) {
                if (behaviors.get(i).startsWith("RETRYING|")) retryIdx = i;
                if (behaviors.get(i).startsWith("ATTEMPT_START") && retryIdx >= 0) {
                    assertThat(i).as("RETRYING 后必须紧跟新的 ATTEMPT_START 检查点").isGreaterThan(retryIdx);
                    break;
                }
            }
            assertThat(behaviors.get(retryIdx)).contains("自动重试").contains("timeout");
            assertThat(transcript.fullText()).doesNotContain("半截正文");
            // 原始流式通道确实收到过失败尝试文本（由 UI 检查点协议回滚显示），这里确认协议被触发过
            assertThat(streamed.toString()).contains("半截正文").contains("最终结论");
        } finally {
            client.removeModelBehaviorConsumer(behaviorConsumer);
            runtime.shutdown();
        }
    }
}
