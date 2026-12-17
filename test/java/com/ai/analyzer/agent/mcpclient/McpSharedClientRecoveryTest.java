package com.ai.analyzer.agent.mcpclient;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 回归：共享 MCP 连接变“僵尸”（isInitialized 仍是 true，但请求永不返回/超时）时，
 * 不能一直粘住所有 agent；注册/调用失败后应驱逐旧连接并自动重连新会话。
 */
@DisplayName("AgentScopeMcpManager - 共享 MCP 连接失效自动重连")
class McpSharedClientRecoveryTest {

    private HttpServer server;
    private final ObjectMapper om = new ObjectMapper();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "mock-mcp");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/", this::handle);
        server.start();
    }

    @AfterEach
    void stopServer() throws Exception {
        clearShared();
        server.stop(0);
    }

    private String baseUrl() {
        // /mcp 结尾只走 Streamable HTTP（不先试 SSE），测试更聚焦更快
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
    }

    private void handle(HttpExchange ex) throws IOException {
        if (!"POST".equals(ex.getRequestMethod())) {
            respond(ex, 404, "{}", "application/json");
            return;
        }
        String body = readBody(ex);
        JsonNode req;
        try {
            req = om.readTree(body);
        } catch (Exception e) {
            respond(ex, 400, "bad json", "text/plain");
            return;
        }
        JsonNode id = req.get("id");
        if (id == null || id.isNull()) {
            respond(ex, 204, "", "");
            return;
        }
        String idJson = id.isIntegralNumber() ? id.asText() : "\"" + id.asText() + "\"";
        String method = req.path("method").asText("");
        String protocolVersion = req.path("params").path("protocolVersion").asText("2025-06-18");
        String resp;
        if ("initialize".equals(method)) {
            resp = "{\"jsonrpc\":\"2.0\",\"id\":" + idJson
                    + ",\"result\":{\"protocolVersion\":\"" + protocolVersion
                    + "\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"mock-mcp\",\"version\":\"1.0.0\"}}}";
        } else if ("tools/list".equals(method)) {
            resp = "{\"jsonrpc\":\"2.0\",\"id\":" + idJson
                    + ",\"result\":{\"tools\":[{\"name\":\"dummy_tool\",\"description\":\"d\","
                    + "\"inputSchema\":{\"type\":\"object\",\"properties\":{}}}]}}";
        } else if ("tools/call".equals(method)) {
            resp = "{\"jsonrpc\":\"2.0\",\"id\":" + idJson
                    + ",\"result\":{\"content\":[{\"type\":\"text\",\"text\":\"ok-call\"}],\"isError\":false}}";
        } else {
            resp = "{\"jsonrpc\":\"2.0\",\"id\":" + idJson + ",\"result\":{}}";
        }
        respond(ex, 200, resp, "application/json");
    }

    private static String readBody(HttpExchange ex) throws IOException {
        String lengthHeader = ex.getRequestHeaders().getFirst("Content-Length");
        InputStream in = ex.getRequestBody();
        if (lengthHeader != null) {
            try {
                int len = Integer.parseInt(lengthHeader);
                return new String(in.readNBytes(len), StandardCharsets.UTF_8);
            } catch (NumberFormatException ignored) {
            }
        }
        StringBuilder sb = new StringBuilder();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) {
            sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
        }
        return sb.toString();
    }

    private static void respond(HttpExchange ex, int status, String body, String contentType)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        if (!contentType.isEmpty()) ex.getResponseHeaders().set("Content-Type", contentType);
        if (status == 204) {
            ex.sendResponseHeaders(204, -1);
        } else {
            ex.sendResponseHeaders(status, bytes.length);
            if (bytes.length > 0) {
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(bytes);
                }
            }
        }
        ex.close();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, McpClientWrapper> sharedMap() throws Exception {
        Field f = AgentScopeMcpManager.class.getDeclaredField("SHARED_CLIENTS");
        f.setAccessible(true);
        return (Map<String, McpClientWrapper>) f.get(null);
    }

    private static void clearShared() throws Exception {
        Map<String, McpClientWrapper> map = sharedMap();
        for (String k : List.copyOf(map.keySet())) {
            if (k.startsWith("burp-mcp|http://127.0.0.1:")) {
                McpClientWrapper c = map.remove(k);
                if (c != null) {
                    try { c.close(); } catch (Exception ignored) {}
                }
            }
        }
        Field rf = AgentScopeMcpManager.class.getDeclaredField("SHARED_REFS");
        rf.setAccessible(true);
        Map<String, ?> refs = (Map<String, ?>) rf.get(null);
        for (String k : List.copyOf(refs.keySet())) {
            if (k.startsWith("burp-mcp|http://127.0.0.1:")) refs.remove(k);
        }
    }

    private static String keyFor(String url, String authorization) {
        String bearer = AgentScopeMcpManager.normalizeBearer(authorization);
        return "burp-mcp|" + url + "|" + (bearer == null ? "" : Integer.toHexString(bearer.hashCode()));
    }

    /** 模拟失效连接：isInitialized 仍为 true，但所有调用都失败。 */
    private static final class StaleClient extends McpClientWrapper {
        final AtomicBoolean closed = new AtomicBoolean();
        final String errorMessage;
        volatile boolean hang;

        StaleClient(String errorMessage) {
            super("burp-mcp");
            this.errorMessage = errorMessage;
        }

        @Override public boolean isInitialized() { return true; }
        @Override public Mono<Void> initialize() { return Mono.empty(); }
        @Override public Mono<List<McpSchema.Tool>> listTools() {
            return hang ? Mono.never() : Mono.error(new IllegalStateException(errorMessage));
        }
        @Override public Mono<McpSchema.CallToolResult> callTool(String name, Map<String, Object> args) {
            return Mono.error(new IllegalStateException(errorMessage));
        }
        @Override public Mono<McpSchema.CallToolResult> callTool(String name, Map<String, Object> args,
                                                                 Map<String, Object> meta) {
            return Mono.error(new IllegalStateException(errorMessage));
        }
        @Override public void close() { closed.set(true); }
    }

    @Test
    @DisplayName("失效共享连接挂起不响应：listTools 探测超时后驱逐并重连")
    void hangingStaleClientRecoversAfterListToolsTimeout() throws Exception {
        String url = baseUrl();
        String auth = "Bearer stale-test-hang";
        String key = keyFor(url, auth);
        StaleClient stale = new StaleClient("hang");
        stale.hang = true;
        sharedMap().put(key, stale);

        Class<?> handleCls = Class.forName(
                "com.ai.analyzer.agent.mcpclient.AgentScopeMcpManager$SharedHandle");
        Field timeoutField = handleCls.getDeclaredField("listToolsTimeout");
        timeoutField.setAccessible(true);
        Object original = timeoutField.get(null);
        try {
            timeoutField.set(null, Duration.ofMillis(200));
            Toolkit tk = new Toolkit();
            long t0 = System.currentTimeMillis();
            List<McpClientWrapper> clients = AgentScopeMcpManager.registerBurpMcp(tk, url, auth, "recovery-test");
            long elapsed = System.currentTimeMillis() - t0;

            assertThat(clients).hasSize(1);
            assertThat(tk.getToolNames()).contains("dummy_tool");
            assertThat(elapsed).as("探测超时后应较快重连，而不是干等 60s").isLessThan(5_000);
            for (int i = 0; i < 50 && !stale.closed.get(); i++) Thread.sleep(20);
            assertThat(stale.closed).isTrue();
        } finally {
            timeoutField.set(null, original);
            // 复位后清理挂起测试遗留的连接
            McpClientWrapper c = sharedMap().remove(key);
            if (c != null) try { c.close(); } catch (Exception ignored) {}
        }
    }

    @Test
    @DisplayName("注册时命中失效共享连接：驱逐并自动重建新会话，工具注册成功")
    void registrationRecoversFromStaleSharedClient() throws Exception {
        String url = baseUrl();
        String auth = "Bearer stale-test-1";
        String key = keyFor(url, auth);
        StaleClient stale = new StaleClient("stale session: timeout");
        sharedMap().put(key, stale);

        Toolkit tk = new Toolkit();
        List<McpClientWrapper> clients = AgentScopeMcpManager.registerBurpMcp(tk, url, auth, "recovery-test");

        assertThat(clients).hasSize(1);
        assertThat(clients.get(0).isInitialized()).isTrue();
        assertThat(sharedMap().get(key)).isNotSameAs(stale);
        assertThat(tk.getToolNames()).contains("dummy_tool");
        for (int i = 0; i < 50 && !stale.closed.get(); i++) Thread.sleep(20);
        assertThat(stale.closed).as("失效连接应被关闭").isTrue();
    }

    @Test
    @DisplayName("工具调用命中失效共享连接：本次报错，下一次调用自动重连成功")
    void callToolFailureEvictsStaleAndNextCallReconnects() throws Exception {
        String url = baseUrl();
        String auth = "Bearer stale-test-2";
        String key = keyFor(url, auth);

        Toolkit tk = new Toolkit();
        List<McpClientWrapper> clients = AgentScopeMcpManager.registerBurpMcp(tk, url, auth, "recovery-test");
        assertThat(clients).hasSize(1);
        McpClientWrapper shared = clients.get(0);

        // 模拟共享连接在运行中变僵尸
        StaleClient stale = new StaleClient("stale session during tool call");
        sharedMap().put(key, stale);

        assertThatThrownBy(() -> shared.callTool("dummy_tool", Map.of()).block(Duration.ofSeconds(5)))
                .isInstanceOf(IllegalStateException.class);
        for (int i = 0; i < 50 && !stale.closed.get(); i++) Thread.sleep(20);
        assertThat(stale.closed).isTrue();

        // 下一次调用：SharedHandle 应自动用工厂重建新连接并成功
        McpSchema.CallToolResult result = shared.callTool("dummy_tool", Map.of()).block(Duration.ofSeconds(10));
        assertThat(result).isNotNull();
        assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
        assertThat(sharedMap().get(key)).isNotNull().isNotSameAs(stale);
    }
}
