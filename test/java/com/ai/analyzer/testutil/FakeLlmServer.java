package com.ai.analyzer.testutil;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 本地假 OpenAI 兼容服务（/v1/chat/completions，SSE）。
 * 记录每次请求体；请求体包含 {@link #hangMarker} 时先吐一段内容然后挂起（模拟长时间不返回的模型），
 * 直到 {@link #release()} 或超时。
 */
public final class FakeLlmServer implements AutoCloseable {

    public final List<String> bodies = new CopyOnWriteArrayList<>();
    private final HttpServer server;
    public volatile String hangMarker;
    public volatile String replyText = "ack";
    private volatile CountDownLatch release = new CountDownLatch(1);
    private volatile CountDownLatch hanging = new CountDownLatch(1);

    public FakeLlmServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "fake-llm");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/v1/chat/completions", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(body);
            ex.getResponseHeaders().add("Content-Type", "text/event-stream");
            ex.sendResponseHeaders(200, 0);
            try (OutputStream out = ex.getResponseBody()) {
                String marker = hangMarker;
                if (marker != null && body.contains(marker)) {
                    out.write(chunk("partial-").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    hanging.countDown();
                    try {
                        release.await(60, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                    }
                }
                out.write((chunk(replyText) + finish()).getBytes(StandardCharsets.UTF_8));
            } catch (IOException ignored) {
                // 客户端已断开（取消）
            }
        });
        server.start();
    }

    private static String chunk(String text) {
        return "data: {\"choices\":[{\"index\":0,\"delta\":{\"content\":"
                + new com.google.gson.Gson().toJson(text) + "}}]}\n\n";
    }

    private static String finish() {
        return "data: {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n";
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    public String lastBody() {
        return bodies.isEmpty() ? "" : bodies.get(bodies.size() - 1);
    }

    /** 等待某个请求进入挂起状态。 */
    public boolean awaitHanging(long ms) throws InterruptedException {
        return hanging.await(ms, TimeUnit.MILLISECONDS);
    }

    public void release() {
        release.countDown();
    }

    /** 准备等待下一次挂起（已挂起的请求保持挂起）。 */
    public void expectAnotherHang() {
        hanging = new CountDownLatch(1);
    }

    @Override
    public void close() {
        release.countDown();
        server.stop(0);
    }
}
