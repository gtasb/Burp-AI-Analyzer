package com.ai.analyzer.agent.mcpclient;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** 插件日志落盘到 ~/ai-analyzer-logs：MCP 地址里的凭据必须抹掉。 */
@DisplayName("MCP 日志脱敏")
class McpLogRedactionTest {

    private static final String SECRET = "Zx9Qw3Er5Ty7Ui1Op2As4Df6Gh8Jk0Lm";

    @ParameterizedTest
    @ValueSource(strings = {
            "streamableHttp|https://mcp.tavily.com/mcp/?tavilyApiKey=" + SECRET + "|0|",
            "burp-mcp|http://127.0.0.1:9876/" + SECRET + "/|",
            "https://user:" + SECRET + "@mcp.example.com/sse",
            "https://mcp.example.com/sse?jwt=" + SECRET,
            "https://mcp.example.com/sse?pwd=" + SECRET + "&x=1",
            "npx some-mcp --api-key " + SECRET,
            "npx some-mcp --token=" + SECRET,
            "Authorization failed for sk-" + SECRET,
            "https://mcp.example.com/eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.c2lnbmF0dXJlLXZhbHVlLWhlcmU=/sse"
    })
    void secrets_never_reach_logs(String text) {
        String out = AgentScopeMcpManager.redact(text);
        assertThat(out).doesNotContain(SECRET).doesNotContain("eyJzdWIiOiIxIn0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://127.0.0.1:9876/", "https://mcp.example.com/sse", "tavily-remote-mcp (streamableHttp)"})
    void ordinary_addresses_stay_readable(String text) {
        assertThat(AgentScopeMcpManager.redact(text)).isEqualTo(text);
    }
}
