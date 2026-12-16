package com.ai.analyzer.core;

import com.ai.analyzer.core.AgentConfig.ApiProvider;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 「模型思考强度」到各 provider 请求体的映射回归：
 * OpenAI 兼容 → reasoning_effort；DashScope → enable_thinking + thinking_budget；
 * 默认（空）不发送任何强度字段。用本地 HTTP 服务捕获真实请求体。
 */
@DisplayName("Thinking effort → provider request mapping")
class ThinkingEffortPassThroughTest {

    private static HttpServer startCapture(AtomicReference<String> captured) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            captured.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String sse = "data: {\"id\":\"1\",\"object\":\"chat.completion.chunk\","
                    + "\"choices\":[{\"index\":0,\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}]}\n\n"
                    + "data: [DONE]\n\n";
            byte[] bytes = sse.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        return server;
    }

    private static void sendOnce(io.agentscope.core.model.Model model) {
        Msg user = Msg.builder().name("user").role(MsgRole.USER).textContent("hi").build();
        try {
            model.stream(List.of(user), List.of(), null).blockLast();
        } catch (Exception ignored) {
            // 假响应只用于捕获请求体
        }
    }

    @Test
    @DisplayName("OpenAI-compatible: high → reasoning_effort=high")
    void openAiSendsReasoningEffort() throws Exception {
        AtomicReference<String> captured = new AtomicReference<>();
        HttpServer server = startCapture(captured);
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            var model = AgentScopeModelFactory.create(
                    ApiProvider.OPENAI_COMPATIBLE, "sk-test", baseUrl, "gpt-5-mini", false, "", "high");
            sendOnce(model);
            assertThat(captured.get()).isNotNull().contains("\"reasoning_effort\":\"high\"");
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("OpenAI-compatible: default effort omits reasoning_effort")
    void openAiDefaultOmitsField() throws Exception {
        AtomicReference<String> captured = new AtomicReference<>();
        HttpServer server = startCapture(captured);
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            var model = AgentScopeModelFactory.create(
                    ApiProvider.OPENAI_COMPATIBLE, "sk-test", baseUrl, "gpt-5-mini", false, "", "");
            sendOnce(model);
            assertThat(captured.get()).isNotNull().doesNotContain("reasoning_effort");
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("custom parameters override the UI effort")
    void customParametersWin() throws Exception {
        AtomicReference<String> captured = new AtomicReference<>();
        HttpServer server = startCapture(captured);
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            var model = AgentScopeModelFactory.create(
                    ApiProvider.OPENAI_COMPATIBLE, "sk-test", baseUrl, "gpt-5-mini", false,
                    "{\"reasoning_effort\":\"low\"}", "high");
            sendOnce(model);
            assertThat(captured.get()).isNotNull()
                    .contains("\"reasoning_effort\":\"low\"")
                    .doesNotContain("\"reasoning_effort\":\"high\"");
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("DashScope: medium → enable_thinking=true + thinking_budget=4096")
    void dashScopeSendsThinkingBudget() throws Exception {
        AtomicReference<String> captured = new AtomicReference<>();
        HttpServer server = startCapture(captured);
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1";
            var model = AgentScopeModelFactory.create(
                    ApiProvider.DASHSCOPE, "sk-test", baseUrl, "qwen3-max", false, "", "medium");
            sendOnce(model);
            String body = captured.get();
            assertThat(body).isNotNull()
                    .contains("\"enable_thinking\":true")
                    .contains("\"thinking_budget\":4096");
        } finally {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("effort → budget mapping")
    void budgetMapping() {
        assertThat(AgentScopeModelFactory.budgetForEffort("minimal")).isEqualTo(1024);
        assertThat(AgentScopeModelFactory.budgetForEffort("low")).isEqualTo(1024);
        assertThat(AgentScopeModelFactory.budgetForEffort("medium")).isEqualTo(4096);
        assertThat(AgentScopeModelFactory.budgetForEffort("high")).isEqualTo(8192);
        assertThat(AgentScopeModelFactory.budgetForEffort("max")).isEqualTo(8192);
        assertThat(AgentScopeModelFactory.budgetForEffort("")).isNull();
        assertThat(AgentScopeModelFactory.budgetForEffort("none")).isNull();
        assertThat(AgentScopeModelFactory.budgetForEffort("bogus")).isNull();
    }

    @Test
    @DisplayName("effort values normalize to known levels")
    void effortNormalization() {
        assertThat(AgentScopeModelFactory.normalizeEffort(" HIGH ")).isEqualTo("high");
        assertThat(AgentScopeModelFactory.normalizeEffort("none")).isEqualTo("none");
        assertThat(AgentScopeModelFactory.normalizeEffort("xhigh")).isEqualTo("xhigh");
        assertThat(AgentScopeModelFactory.normalizeEffort("max")).isEqualTo("max");
        assertThat(AgentScopeModelFactory.normalizeEffort("extra")).isEqualTo("extra");
        assertThat(AgentScopeModelFactory.normalizeEffort("bogus")).isEmpty();
        assertThat(AgentScopeModelFactory.normalizeEffort(null)).isEmpty();
    }

    @Test
    @DisplayName("OpenCode Go/DeepSeek: max 原样透传为顶层 reasoning_effort")
    void openCodeGoMaxEffortPassThrough() throws Exception {
        AtomicReference<String> captured = new AtomicReference<>();
        HttpServer server = startCapture(captured);
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            var model = AgentScopeModelFactory.create(
                    ApiProvider.OPENCODE_GO, "sk-test", baseUrl, "deepseek-v4.1-flash", false, "", "max");
            sendOnce(model);
            assertThat(captured.get()).isNotNull().contains("\"reasoning_effort\":\"max\"");
        } finally {
            server.stop(0);
        }
    }
}
