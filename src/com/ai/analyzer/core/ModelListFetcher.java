package com.ai.analyzer.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 各 provider 的「模型列表」接口适配。
 *
 * <p>各家 base URL 的形态不统一（有的带 /v1、有的带 /api/v1、用户可以粘贴完整 endpoint），
 * 这里统一归一化，避免出现 {@code /v1/v1/models} 这种必然 404 的拼接。
 * Anthropic 的 /v1/models 使用 x-api-key + anthropic-version，而不是 Bearer。
 */
public final class ModelListFetcher {

    private ModelListFetcher() {
    }

    /** 根据 provider 与用户填写的 base URL 计算模型列表 endpoint。 */
    public static String endpoint(String provider, String apiUrl) {
        String base = trimTrailingSlashes(apiUrl == null ? "" : apiUrl.trim());
        boolean anthropic = "Anthropic兼容".equals(provider);
        boolean dashscope = "DashScope".equals(provider);

        if (base.isEmpty()) {
            base = anthropic ? "https://api.anthropic.com"
                    : dashscope ? "https://dashscope.aliyuncs.com/api/v1"
                    : "https://api.openai.com/v1";
        }
        if (base.endsWith("/models")) {
            return base;
        }
        if (base.endsWith("/api/v1") || base.endsWith("/v1")) {
            return base + "/models";
        }
        if (dashscope) {
            return base + "/api/v1/models";
        }
        return base + "/v1/models";
    }

    /** 请求头：Anthropic 官方域名只发 x-api-key；兼容网关额外保留 Authorization。
     *  OpenCode Go（opencode.ai）在 Cloudflare 后面，无 UA 会被拒——显式补。
     *  匿名通道（provider「OpenCode 匿名(免费)」）凭证固定 public。 */
    static Map<String, String> headers(String provider, String apiUrl, String apiKey) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Accept", "application/json");
        if ("OpenCode 匿名(免费)".equals(provider)) {
            headers.put("Authorization", "Bearer "
                    + ((apiKey == null || apiKey.isBlank()) ? "public" : apiKey));
        } else if ("Anthropic兼容".equals(provider)) {
            headers.put("anthropic-version", "2023-06-01");
            headers.put("x-api-key", apiKey);
            if (!isNativeAnthropic(apiUrl)) {
                headers.put("Authorization", "Bearer " + apiKey);
            }
        } else {
            headers.put("Authorization", "Bearer " + apiKey);
        }
        if ("OpenCode Go".equals(provider) || isOpenCodeUrl(apiUrl)) {
            headers.put("User-Agent", "burp-ai-analyzer/1.4");
        }
        return headers;
    }

    /** URL host 是否指向 OpenCode 网关（opencode.ai）。 */
    static boolean isOpenCodeUrl(String apiUrl) {
        try {
            if (apiUrl == null || apiUrl.isBlank()) return false;
            String host = URI.create(trimTrailingSlashes(apiUrl.trim())).getHost();
            return host != null && (host.equalsIgnoreCase("opencode.ai") || host.toLowerCase().endsWith(".opencode.ai"));
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isNativeAnthropic(String apiUrl) {
        try {
            if (apiUrl == null || apiUrl.isBlank()) return true;
            String host = URI.create(trimTrailingSlashes(apiUrl.trim())).getHost();
            return host != null && (host.equals("api.anthropic.com") || host.endsWith(".anthropic.com"));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 拉取模型列表。返回按名称排序的模型 id；网络/HTTP 错误抛出异常（由调用方记录日志）。
     */
    public static List<String> fetch(String provider, String apiUrl, String apiKey)
            throws IOException, InterruptedException {
        return parseModels(fetchBody(provider, apiUrl, apiKey));
    }

    /**
     * 模型条目 + 尽力而为的思考强度能力元数据。
     * {@code reasoningSupported} 为 null 表示该 provider/网关没有提供可判定的元数据（未知，不是不支持）；
     * {@code efforts} 为元数据里声明的可选强度（通常为空，UI 仍应允许手动选择）。
     */
    public record ModelEntry(String id, Boolean reasoningSupported, List<String> efforts) {
        public ModelEntry(String id) {
            this(id, null, List.of());
        }
    }

    /** 同 {@link #fetch}，但保留每条模型的思考强度能力提示（大多数官方 /models 并不提供）。 */
    public static List<ModelEntry> fetchModelsDetailed(String provider, String apiUrl, String apiKey)
            throws IOException, InterruptedException {
        return parseModelsDetailed(fetchBody(provider, apiUrl, apiKey));
    }

    private static String fetchBody(String provider, String apiUrl, String apiKey)
            throws IOException, InterruptedException {
        // OpenCode 匿名通道无需 key（凭证固定 public；/models 仅需 Bearer + UA）
        boolean anon = "OpenCode 匿名(免费)".equals(provider);
        if (!anon && (apiKey == null || apiKey.isBlank())) {
            throw new IllegalArgumentException("API Key 不能为空");
        }
        String effectiveKey = (apiKey == null || apiKey.isBlank())
                ? (anon ? "public" : apiKey)
                : apiKey;
        String endpoint = endpoint(provider, apiUrl);
        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                // 不自动跟随：重定向会把 Authorization / x-api-key 原样带到别的主机
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        URI uri = URI.create(endpoint);
        HttpResponse<String> resp = null;
        for (int hop = 0; hop <= 3; hop++) {
            HttpRequest.Builder rb = HttpRequest.newBuilder()
                    .uri(uri)
                    .timeout(Duration.ofSeconds(15))
                    .GET();
            headers(provider, apiUrl, effectiveKey).forEach(rb::header);
            resp = client.send(rb.build(), HttpResponse.BodyHandlers.ofString());
            int code = resp.statusCode();
            if (code < 300 || code >= 400 || hop == 3) break;
            String location = resp.headers().firstValue("Location").orElse(null);
            if (location == null) break;
            URI next = uri.resolve(location);
            if (!sameOrigin(uri, next)) {
                throw new IOException("模型列表接口重定向到其他主机（" + next.getHost()
                        + "），为避免泄露 API Key 未跟随；请直接填写该地址");
            }
            uri = next;
        }
        if (resp.statusCode() != 200) {
            throw new IOException("模型列表接口 HTTP " + resp.statusCode() + " @ " + endpoint
                    + "；响应: " + truncate(resp.body(), 500));
        }
        return resp.body();
    }

    /** 同主机、同端口，且不从 https 降级为 http。 */
    static boolean sameOrigin(URI from, URI to) {
        if (to.getHost() == null || from.getHost() == null) return false;
        if (!from.getHost().equalsIgnoreCase(to.getHost())) return false;
        if ("https".equalsIgnoreCase(from.getScheme()) && !"https".equalsIgnoreCase(to.getScheme())) return false;
        return portOf(from) == portOf(to);
    }

    private static int portOf(URI u) {
        if (u.getPort() != -1) return u.getPort();
        return "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80;
    }

    /** 兼容 {data:[{id}]}（OpenAI/Anthropic）与 {models:[{name|id}]}（部分网关）。 */
    static List<String> parseModels(String body) {
        List<String> models = new ArrayList<>();
        if (body == null || body.isBlank()) {
            return models;
        }
        JsonElement root = JsonParser.parseString(body);
        // 部分网关直接返回顶层数组：[{id:...}] 或 ["model-a","model-b"]
        if (root.isJsonArray()) {
            for (JsonElement el : root.getAsJsonArray()) {
                if (el.isJsonPrimitive()) {
                    addIfPresent(models, el.getAsString());
                } else if (el.isJsonObject()) {
                    JsonObject o = el.getAsJsonObject();
                    addIfPresent(models, firstString(o, "id", "name"));
                }
            }
            models.sort(String::compareTo);
            return models;
        }
        if (!root.isJsonObject()) {
            return models;
        }
        JsonObject obj = root.getAsJsonObject();
        JsonArray arr = null;
        if (obj.has("data") && obj.get("data").isJsonArray()) {
            arr = obj.getAsJsonArray("data");
        } else if (obj.has("models") && obj.get("models").isJsonArray()) {
            arr = obj.getAsJsonArray("models");
        }
        if (arr == null) {
            return models;
        }
        for (JsonElement el : arr) {
            if (!el.isJsonObject()) continue;
            JsonObject o = el.getAsJsonObject();
            addIfPresent(models, firstString(o, "id", "name"));
        }
        models.sort(String::compareTo);
        return models;
    }

    private static String firstString(JsonObject o, String... keys) {
        for (String k : keys) {
            if (o.has(k) && o.get(k).isJsonPrimitive() && !o.get(k).isJsonNull()) {
                return o.get(k).getAsString();
            }
        }
        return null;
    }

    /** 解析模型条目及其思考强度能力提示（尽力而为：缺失即视为未知）。 */
    static List<ModelEntry> parseModelsDetailed(String body) {
        List<ModelEntry> entries = new ArrayList<>();
        if (body == null || body.isBlank()) {
            return entries;
        }
        JsonElement root = JsonParser.parseString(body);
        List<JsonObject> objects = new ArrayList<>();
        if (root.isJsonArray()) {
            for (JsonElement el : root.getAsJsonArray()) {
                if (el.isJsonObject()) objects.add(el.getAsJsonObject());
            }
        } else if (root.isJsonObject()) {
            JsonObject obj = root.getAsJsonObject();
            JsonArray arr = null;
            if (obj.has("data") && obj.get("data").isJsonArray()) {
                arr = obj.getAsJsonArray("data");
            } else if (obj.has("models") && obj.get("models").isJsonArray()) {
                arr = obj.getAsJsonArray("models");
            }
            if (arr != null) {
                for (JsonElement el : arr) {
                    if (el.isJsonObject()) objects.add(el.getAsJsonObject());
                }
            }
        }
        for (JsonObject o : objects) {
            String id = firstString(o, "id", "name");
            if (id == null || id.isBlank() || entries.stream().anyMatch(e -> e.id().equals(id))) {
                continue;
            }
            ReasoningInfo info = reasoningInfo(o);
            entries.add(new ModelEntry(id, info.supported, info.efforts));
        }
        entries.sort((a, b) -> a.id().compareTo(b.id()));
        return entries;
    }

    private static final class ReasoningInfo {
        Boolean supported;
        List<String> efforts = List.of();
    }

    /**
     * 从各家网关五花八门的元数据里嗅探「是否支持思考强度」：
     * OpenRouter 风格 supported_parameters、capabilities 对象、直接布尔字段、
     * reasoning_effort(s)/efforts 列表等。全部缺失时保持 null（未知）。
     */
    private static ReasoningInfo reasoningInfo(JsonObject o) {
        ReasoningInfo info = new ReasoningInfo();
        // 1) supported_parameters: ["reasoning", "reasoning_effort", ...]
        JsonElement sp = o.get("supported_parameters");
        if (sp != null && sp.isJsonArray()) {
            for (JsonElement el : sp.getAsJsonArray()) {
                if (!el.isJsonPrimitive()) continue;
                String p = el.getAsString().toLowerCase(java.util.Locale.ROOT);
                if (p.contains("reasoning") || p.equals("thinking")) {
                    info.supported = Boolean.TRUE;
                }
            }
        }
        // 2) capabilities 对象（布尔或嵌套 reasoning 对象）
        JsonElement caps = o.get("capabilities");
        if (caps != null && caps.isJsonObject()) {
            JsonObject c = caps.getAsJsonObject();
            for (String k : new String[]{"reasoning", "thinking", "supports_reasoning", "extended_thinking"}) {
                JsonElement v = c.get(k);
                if (v == null || v.isJsonNull()) continue;
                if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isBoolean()) {
                    if (v.getAsBoolean()) info.supported = Boolean.TRUE;
                } else if (v.isJsonObject()) {
                    JsonElement s = v.getAsJsonObject().get("supported");
                    if (s != null && s.isJsonPrimitive() && s.getAsJsonPrimitive().isBoolean() && s.getAsBoolean()) {
                        info.supported = Boolean.TRUE;
                    }
                }
            }
            collectEfforts(c.get("reasoning_efforts"), info);
            JsonElement r = c.get("reasoning");
            if (r != null && r.isJsonObject()) {
                collectEfforts(r.getAsJsonObject().get("efforts"), info);
            }
        }
        // 3) 顶层直接布尔字段
        for (String k : new String[]{"reasoning", "thinking", "supports_reasoning", "supports_thinking"}) {
            JsonElement v = o.get(k);
            if (v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isBoolean() && v.getAsBoolean()) {
                info.supported = Boolean.TRUE;
            }
        }
        // 4) 强度列表（字符串 / 数组 / 对象键）
        collectEfforts(o.get("reasoning_effort"), info);
        collectEfforts(o.get("reasoning_efforts"), info);
        collectEfforts(o.get("efforts"), info);
        // 5) tags/features 数组
        for (String k : new String[]{"tags", "features"}) {
            JsonElement v = o.get(k);
            if (v != null && v.isJsonArray()) {
                for (JsonElement el : v.getAsJsonArray()) {
                    if (el.isJsonPrimitive()) {
                        String t = el.getAsString().toLowerCase(java.util.Locale.ROOT);
                        if (t.contains("reasoning") || t.contains("thinking")) info.supported = Boolean.TRUE;
                    }
                }
            }
        }
        if (info.supported == null && !info.efforts.isEmpty()) {
            info.supported = Boolean.TRUE;
        }
        return info;
    }

    /** 已知的思考强度档位（由弱到强）；网关返回的列表按此顺序展示。 */
    static final List<String> EFFORT_LEVELS =
            List.of("none", "minimal", "low", "medium", "high", "extra", "xhigh", "max");

    /** 规范化为已知档位，未知返回 null。 */
    static String normalizeEffortLevel(String raw) {
        if (raw == null) return null;
        String s = raw.trim().toLowerCase(java.util.Locale.ROOT);
        return EFFORT_LEVELS.contains(s) ? s : null;
    }

    private static void collectEfforts(JsonElement el, ReasoningInfo info) {
        if (el == null || el.isJsonNull()) return;
        List<String> out = new ArrayList<>(info.efforts);
        if (el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
            String s = normalizeEffortLevel(el.getAsString());
            if (s != null) out.add(s);
        } else if (el.isJsonArray()) {
            for (JsonElement e : el.getAsJsonArray()) {
                if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()) {
                    String s = normalizeEffortLevel(e.getAsString());
                    if (s != null) out.add(s);
                }
            }
        } else if (el.isJsonObject()) {
            for (String k : el.getAsJsonObject().keySet()) {
                String s = normalizeEffortLevel(k);
                if (s != null) out.add(s);
            }
        }
        info.efforts = out.stream().distinct()
                .sorted(java.util.Comparator.comparingInt(EFFORT_LEVELS::indexOf))
                .toList();
    }

    private static void addIfPresent(List<String> models, String id) {
        if (id != null && !id.isBlank() && !models.contains(id)) {
            models.add(id);
        }
    }

    private static String trimTrailingSlashes(String s) {
        String out = s;
        while (out.endsWith("/")) {
            out = out.substring(0, out.length() - 1);
        }
        return out;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
