package com.ai.analyzer.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 提示词注入的执行环境与工具路由段：
 * Windows 下模型反复用 bash 语法调 execute、MCP 发包工具默认被屏蔽却仍被尝试，
 * 都是提示词缺失环境事实导致的无效重试。
 */
@DisplayName("EnvironmentPrompt - 执行环境与工具路由")
class EnvironmentPromptTest {

    @Test
    @DisplayName("windows_block_mentions_cmd_and_windows_native_commands")
    void windowsBlock() {
        String block = EnvironmentPrompt.environmentBlock(true, "Windows 11", "amd64");
        assertThat(block).contains("cmd.exe")
                .contains("findstr")
                .contains("dir /b")
                .contains("不识别单引号")
                .contains("python -c")
                .contains("乱码")
                .contains("Windows 11");
        assertThat(block).doesNotContain("bash 语法可用");
    }

    @Test
    @DisplayName("posix_block_mentions_sh_and_bash_syntax")
    void posixBlock() {
        String block = EnvironmentPrompt.environmentBlock(true, "Linux", "amd64");
        assertThat(block).contains("sh（bash 语法可用")
                .contains("ls -la")
                .doesNotContain("cmd.exe");
    }

    @Test
    @DisplayName("cli_disabled_block_forbids_shell_commands")
    void cliDisabled() {
        String block = EnvironmentPrompt.environmentBlock(false, "Windows 11", "amd64");
        assertThat(block).contains("当前已禁用");
    }

    @Test
    @DisplayName("routing_marks_mcp_send_tools_disabled_by_default")
    void routingSendToolsDisabled() {
        String routing = EnvironmentPrompt.toolRoutingBlock(true, true, false);
        assertThat(routing).contains("curl_send_request")
                .contains("默认已禁用")
                .contains("repeater_send")
                .contains("失败降级");
    }

    @Test
    @DisplayName("routing_marks_mcp_send_tools_available_when_enabled")
    void routingSendToolsEnabled() {
        String routing = EnvironmentPrompt.toolRoutingBlock(true, true, true);
        assertThat(routing).contains("经常 60s 超时");
    }

    @Test
    @DisplayName("routing_without_mcp_forbids_mcp_tools")
    void routingNoMcp() {
        String routing = EnvironmentPrompt.toolRoutingBlock(true, false, false);
        assertThat(routing).contains("Burp MCP 当前未启用");
    }

    @Test
    @DisplayName("builder_appends_environment_and_routing_sections")
    void builderIntegration() {
        String prompt = new SystemPromptBuilder()
                .enableMcp(true)
                .cliToolEnabled(true)
                .mcpSendToolsEnabled(false)
                .osFacts("Windows 11", "amd64")
                .build();
        assertThat(prompt).contains("# 执行环境")
                .contains("cmd.exe")
                .contains("# 工具选择与失败降级")
                .contains("curl_send_request");
    }
}
