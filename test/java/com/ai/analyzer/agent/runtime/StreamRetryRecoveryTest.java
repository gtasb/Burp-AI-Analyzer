package com.ai.analyzer.agent.runtime;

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

import java.net.SocketTimeoutException;
import java.nio.file.Files;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 流式中途失败（SSE 读超时/连接断开）的自动兜底重试。
 *
 * <p>AgentScope 自带的模型级重试只在首个可见内容之前生效；一旦已经流出
 * thinking/text/tool_call 增量，中途断流会直接失败并终止整轮。这里验证运行时级兜底：
 * 回滚失败尝试、复用会话状态自动重试，且不重复执行已经完成的工具调用。
 */
@DisplayName("流式中途失败自动重试（active HarnessAgent）")
class StreamRetryRecoveryTest {

    static final Gson GSON = new Gson();

    public static final class CountingEchoTool {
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
            if (f == null) return Flux.just(textChunk("UNEXPECTED"), finishChunk("stop"));
            return f.apply(request);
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

    static String partialToolCallChunk(String id, String name, String partialArgs) {
        return "{\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\","
                + "\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"" + id
                + "\",\"type\":\"function\",\"function\":{\"name\":\"" + name + "\",\"arguments\":"
                + GSON.toJson(partialArgs) + "}}]},\"finish_reason\":null}]}";
    }

    static String finishChunk(String reason) {
        return "{\"id\":\"c\",\"object\":\"chat.completion.chunk\",\"created\":1,\"model\":\"m\","
                + "\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"" + reason + "\"}]}";
    }

    static Flux<String> timeoutAfter(String partialText) {
        return Flux.concat(
                Flux.just(textChunk(partialText)),
                Flux.error(new HttpTransportException("SSE stream read failed: timeout",
                        new SocketTimeoutException("timeout"))));
    }

    static Model model(ScriptedTransport transport) {
        // 关闭 AgentScope 模型级重试（maxAttempts=1），单独验证运行时兜底行为
        GenerateOptions opts = GenerateOptions.builder()
                .temperature(0.7)
                .executionConfig(ExecutionConfig.builder().maxAttempts(1).build())
                .build();
        return OpenAIChatModel.builder()
                .apiKey("sk-test").baseUrl("http://127.0.0.1:9/v1").modelName("gpt-test")
                .stream(true).generateOptions(opts).httpTransport(transport).build();
    }

    static AgentScopeAgentRuntime runtime(ScriptedTransport tr, Toolkit toolkit, int maxRetries) throws Exception {
        java.nio.file.Path tmp = Files.createTempDirectory("stream-retry-");
        return AgentScopeAgentRuntime.builder()
                .model(model(tr))
                .toolkit(toolkit == null ? new Toolkit() : toolkit)
                .workspacePath(tmp.resolve("ws"))
                .systemPrompt("You are a test agent.")
                .maxIters(8)
                .stateStoreDir(tmp.resolve("state"))
                .disableMemoryHooks()
                .streamMaxRetries(maxRetries)
                .streamRetryBackoffMs(1, 5)
                .build();
    }

    static final class Collector implements RuntimeEventListener {
        final List<RuntimeEvent> events = new CopyOnWriteArrayList<>();
        final List<Throwable> errors = new CopyOnWriteArrayList<>();
        final AtomicInteger completes = new AtomicInteger();

        @Override
        public void onEvent(RuntimeEvent event) {
            events.add(event);
        }

        @Override
        public void onComplete() {
            completes.incrementAndGet();
        }

        @Override
        public void onError(Throwable error) {
            errors.add(error);
        }

        List<RuntimeEvent> ofType(RuntimeEventType type) {
            return events.stream().filter(e -> e.type() == type).toList();
        }
    }

    @Test
    @DisplayName("首轮模型调用中途超时：回滚并自动重试成功，不重复注入用户消息")
    void midStreamTimeoutRetriesAndCompletes() throws Exception {
        ScriptedTransport tr = new ScriptedTransport()
                .script(req -> timeoutAfter("partial-"))
                .script(req -> Flux.just(textChunk("final-answer"), finishChunk("stop")));
        AgentScopeAgentRuntime rt = runtime(tr, null, 3);
        try {
            Collector c = new Collector();
            StreamSession session = rt.chat("hello", "sess-a", c);
            session.awaitCompletion();

            assertThat(c.errors).isEmpty();
            assertThat(c.ofType(RuntimeEventType.ERROR)).isEmpty();
            assertThat(c.ofType(RuntimeEventType.RETRYING)).hasSize(1);
            assertThat(c.ofType(RuntimeEventType.RETRYING).get(0).text())
                    .contains("1/3").contains("timeout");
            assertThat(c.ofType(RuntimeEventType.MODEL_START)).hasSize(2);
            assertThat(c.ofType(RuntimeEventType.REPLY_END)).hasSize(1);
            assertThat(c.ofType(RuntimeEventType.REPLY_END).get(0).text()).isEqualTo("final-answer");

            // 事件顺序：MODEL_START → TEXT_DELTA(partial-) → RETRYING → MODEL_START → TEXT_DELTA(final) → REPLY_END
            List<RuntimeEventType> types = c.events.stream().map(RuntimeEvent::type).toList();
            int retryIdx = types.indexOf(RuntimeEventType.RETRYING);
            assertThat(retryIdx).isGreaterThan(0);
            assertThat(types.subList(0, retryIdx)).contains(RuntimeEventType.MODEL_START, RuntimeEventType.TEXT_DELTA);
            assertThat(types.subList(retryIdx + 1, types.size()))
                    .contains(RuntimeEventType.MODEL_START, RuntimeEventType.TEXT_DELTA, RuntimeEventType.REPLY_END);

            assertThat(tr.bodies).hasSize(2);
            assertThat(tr.bodies.get(1))
                    .doesNotContain("partial-")
                    .doesNotContain("\"role\":\"assistant\"");
            // 第二次请求只包含原始用户输入一次
            assertThat(countOccurrences(tr.bodies.get(1), "hello")).isEqualTo(1);
        } finally {
            rt.shutdown();
        }
    }

    @Test
    @DisplayName("工具执行后下一次模型调用中途超时：复用历史重试，工具不重复执行")
    void timeoutAfterToolCallResumesWithoutReRunningTool() throws Exception {
        ScriptedTransport tr = new ScriptedTransport()
                .script(req -> Flux.just(toolCallChunk("call_1", "echo", "{\"x\":\"v\"}")))
                .script(req -> timeoutAfter("partial-"))
                .script(req -> Flux.just(textChunk("after-resume"), finishChunk("stop")));
        Toolkit toolkit = new Toolkit();
        CountingEchoTool echo = new CountingEchoTool();
        toolkit.registerTool(echo);
        AgentScopeAgentRuntime rt = runtime(tr, toolkit, 3);
        try {
            Collector c = new Collector();
            StreamSession session = rt.chat("go", "sess-b", c);
            session.awaitCompletion();

            assertThat(c.errors).isEmpty();
            assertThat(c.ofType(RuntimeEventType.RETRYING)).hasSize(1);
            assertThat(c.ofType(RuntimeEventType.TOOL_END)).hasSize(1);
            assertThat(echo.calls.get()).as("工具只能执行一次").isEqualTo(1);
            assertThat(tr.bodies).hasSize(3);
            // 第三次请求必须保留完整工具往返历史，且没有把失败尝试的半截文本/工具调用带进去
            String body3 = tr.bodies.get(2);
            assertThat(body3).contains("\"tool_calls\"").contains("echo").contains("ok:v");
            assertThat(body3).doesNotContain("partial-");
            assertThat(countOccurrences(body3, "go")).isGreaterThanOrEqualTo(1);
            assertThat(countBodyMessages(body3)).isEqualTo(4);
        } finally {
            rt.shutdown();
        }
    }

    @Test
    @DisplayName("工具调用参数流到一半超时：回滚半截工具调用并重试成功")
    void timeoutDuringPartialToolCallArgsRetriesCleanly() throws Exception {
        ScriptedTransport tr = new ScriptedTransport()
                .script(req -> Flux.concat(
                        Flux.just(partialToolCallChunk("call_bad", "echo", "{\"x\":\"unfin")),
                        timeoutAfterError()))
                .script(req -> Flux.just(textChunk("recovered"), finishChunk("stop")));
        Toolkit toolkit = new Toolkit();
        CountingEchoTool echo = new CountingEchoTool();
        toolkit.registerTool(echo);
        AgentScopeAgentRuntime rt = runtime(tr, toolkit, 3);
        try {
            Collector c = new Collector();
            StreamSession session = rt.chat("go2", "sess-c", c);
            session.awaitCompletion();

            assertThat(c.errors).isEmpty();
            assertThat(c.ofType(RuntimeEventType.RETRYING)).hasSize(1);
            assertThat(c.ofType(RuntimeEventType.TOOL_END)).isEmpty();
            assertThat(echo.calls.get()).isZero();
            assertThat(tr.bodies).hasSize(2);
            String retryBody = tr.bodies.get(1);
            assertThat(retryBody)
                    .doesNotContain("call_bad")
                    .doesNotContain("unfin")
                    .doesNotContain("\"tool_calls\"");
        } finally {
            rt.shutdown();
        }
    }

    static Flux<String> timeoutAfterError() {
        return Flux.error(new HttpTransportException("SSE stream read failed: timeout",
                new SocketTimeoutException("timeout")));
    }

    @Test
    @DisplayName("不可重试错误（401）不自动重试，按原样上报")
    void nonRetryableErrorFailsImmediately() throws Exception {
        ScriptedTransport tr = new ScriptedTransport()
                .script(req -> Flux.concat(
                        Flux.just(textChunk("partial-")),
                        Flux.error(new HttpTransportException("HTTP error 401", 401, "unauthorized"))));
        AgentScopeAgentRuntime rt = runtime(tr, null, 3);
        try {
            Collector c = new Collector();
            StreamSession session = rt.chat("hi", "sess-d", c);
            assertThatThrownBy(session::awaitCompletion).isInstanceOf(RuntimeException.class);

            assertThat(c.ofType(RuntimeEventType.RETRYING)).isEmpty();
            assertThat(c.ofType(RuntimeEventType.ERROR)).hasSize(1);
            assertThat(c.errors).hasSize(1);
            assertThat(tr.bodies).hasSize(1);
        } finally {
            rt.shutdown();
        }
    }

    @Test
    @DisplayName("重试次数用尽后上报最终错误")
    void retriesExhaustedReportsFinalError() throws Exception {
        ScriptedTransport tr = new ScriptedTransport()
                .script(req -> timeoutAfter("p1"))
                .script(req -> timeoutAfter("p2"))
                .script(req -> timeoutAfter("p3"));
        AgentScopeAgentRuntime rt = runtime(tr, null, 2);
        try {
            Collector c = new Collector();
            StreamSession session = rt.chat("hi", "sess-e", c);
            assertThatThrownBy(session::awaitCompletion).isInstanceOf(RuntimeException.class);

            assertThat(tr.bodies).hasSize(3);
            assertThat(c.ofType(RuntimeEventType.RETRYING)).hasSize(2);
            assertThat(c.ofType(RuntimeEventType.RETRYING).get(1).text()).contains("2/2");
            assertThat(c.ofType(RuntimeEventType.ERROR)).hasSize(1);
            assertThat(c.errors).hasSize(1);
        } finally {
            rt.shutdown();
        }
    }

    @Test
    @DisplayName("尚未输出任何内容的前置错误不叠加重试（模型级重试已覆盖）")
    void preContentErrorIsNotOuterRetried() throws Exception {
        // 自定义最小 Model（不经 ModelUtils 的模型级重试）精确验证运行时判定：
        // 没有流出任何可见内容时，运行时不应在外面再叠一层重试。
        AtomicInteger calls = new AtomicInteger();
        Model noRetryModel = new Model() {
            @Override
            public Flux<io.agentscope.core.model.ChatResponse> stream(
                    List<io.agentscope.core.message.Msg> msgs,
                    List<io.agentscope.core.model.ToolSchema> tools,
                    GenerateOptions options) {
                calls.incrementAndGet();
                return Flux.error(new HttpTransportException("SSE stream read failed: timeout",
                        new SocketTimeoutException("timeout")));
            }

            @Override
            public String getModelName() {
                return "stub-pre-content";
            }
        };
        java.nio.file.Path tmp = Files.createTempDirectory("stream-retry-pre-");
        AgentScopeAgentRuntime rt = AgentScopeAgentRuntime.builder()
                .model(noRetryModel)
                .toolkit(new Toolkit())
                .workspacePath(tmp.resolve("ws"))
                .systemPrompt("You are a test agent.")
                .maxIters(4)
                .stateStoreDir(tmp.resolve("state"))
                .disableMemoryHooks()
                .streamMaxRetries(3)
                .streamRetryBackoffMs(1, 5)
                .build();
        try {
            Collector c = new Collector();
            StreamSession session = rt.chat("hi", "sess-f", c);
            assertThatThrownBy(session::awaitCompletion).isInstanceOf(RuntimeException.class);

            assertThat(calls.get()).isEqualTo(1);
            assertThat(c.ofType(RuntimeEventType.RETRYING)).isEmpty();
            assertThat(c.ofType(RuntimeEventType.ERROR)).hasSize(1);
        } finally {
            rt.shutdown();
        }
    }

    private static int countOccurrences(String text, String sub) {
        int count = 0;
        int idx = 0;
        while ((idx = text.indexOf(sub, idx)) >= 0) {
            count++;
            idx += sub.length();
        }
        return count;
    }

    private static int countBodyMessages(String body) {
        com.google.gson.JsonObject obj = com.google.gson.JsonParser.parseString(body).getAsJsonObject();
        return obj.getAsJsonArray("messages").size();
    }
}
