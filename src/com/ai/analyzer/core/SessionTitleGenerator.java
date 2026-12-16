package com.ai.analyzer.core;

import io.agentscope.core.message.ContentBlock;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.MsgRole;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;

import java.time.Duration;
import java.util.List;

/**
 * 用一次轻量模型调用给主动分析会话起标题（Claude Code 风格）。
 *
 * <p>不经过 HarnessAgent（那会连 MCP/工具一起构建），直接复用当前配置的
 * {@link AgentScopeModelFactory} 模型发一条无工具的 chat 请求。调用方负责在后台线程执行，
 * 成功后用 {@link SessionStore#autoTitleSession} 定型；任何失败都应视为“没有自动标题”，
 * 不影响分析本身。
 */
public final class SessionTitleGenerator {

    private static final String SYSTEM_PROMPT = """
            你是会话命名助手。根据下面这次安全分析会话的内容，起一个简洁的中文标题：
            6-16 个字，概括分析目标或核心结论；不要引号、不要句号、不要“标题：”之类前缀；
            只输出标题本身，不要解释。""";

    private SessionTitleGenerator() {
    }

    /** 生成标题；失败或模型返回空内容时返回 null（调用方保持原标题）。 */
    public static String generate(AgentConfig config, String userPrompt, String conclusion) throws Exception {
        if (config == null) return null;
        Model model = AgentScopeModelFactory.create(config.getApiProvider(), config.getApiKey(),
                config.getApiUrl(), config.getModel(), false,
                config.getCustomParameters(), "");
        String userText = "用户请求:\n" + clip(userPrompt, 1200)
                + "\n\n分析结论（节选）:\n" + clip(conclusion, 1200);
        List<Msg> msgs = List.of(
                Msg.builder().role(MsgRole.SYSTEM).textContent(SYSTEM_PROMPT).build(),
                Msg.builder().role(MsgRole.USER).textContent(userText).build());
        // 流式响应按块增量返回（末尾 finish 帧 content 为空），必须累积每块的 TextBlock
        StringBuilder text = new StringBuilder();
        model.stream(msgs, List.of(), GenerateOptions.builder().temperature(0.2).build())
                .doOnNext(resp -> appendText(text, resp))
                .blockLast(Duration.ofSeconds(45));
        return sanitize(text.toString());
    }

    /** 只累积文本增量块；ThinkingBlock 与末尾空的 finish 帧忽略。 */
    static void appendText(StringBuilder text, ChatResponse resp) {
        if (resp == null || resp.getContent() == null) return;
        for (ContentBlock b : resp.getContent()) {
            if (b instanceof TextBlock tb && tb.getText() != null) {
                text.append(tb.getText());
            }
        }
    }

    /** 去掉换行/引号/前缀，超长截断；空内容返回 null。 */
    static String sanitize(String raw) {
        if (raw == null) return null;
        String t = raw.trim().replaceAll("\\s+", " ");
        t = t.replaceFirst("^[#\\s]*(标题|会话标题|Session title)\\s*[:：]\\s*", "");
        while (t.length() >= 2 && (t.startsWith("\"") && t.endsWith("\"")
                || t.startsWith("“") && t.endsWith("”")
                || t.startsWith("'") && t.endsWith("'")
                || t.startsWith("「") && t.endsWith("」"))) {
            t = t.substring(1, t.length() - 1).trim();
        }
        t = t.replaceAll("[。.!！?？]+$", "").trim();
        if (t.isEmpty()) return null;
        return t.length() > 40 ? t.substring(0, 39) + "…" : t;
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() <= max ? t : t.substring(0, max);
    }
}
