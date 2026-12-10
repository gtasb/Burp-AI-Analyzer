package com.ai.analyzer.core;

import java.util.Locale;

/**
 * 执行环境与工具路由提示段（主动/被动两套 SystemPromptBuilder 共用）。
 *
 * <p>动机（用户 2026-12-10 反馈）：模型在 Windows 上经常用 bash 语法（ls/cat/mkdir -p/
 * export/for..do）调 execute、Burp MCP 调用失败后原样重试、参数名写错导致整轮重来，
 * 浪费 token 与上下文。把 OS/shell/编码事实和「工具选择 + 失败降级」规则直接注入提示词，
 * 属于预防层；执行前的近义调用修复由 ToolCallGuardMiddleware 兜底。
 */
public final class EnvironmentPrompt {

    private EnvironmentPrompt() {
    }

    public static boolean windows(String osName) {
        String os = osName != null ? osName : System.getProperty("os.name", "");
        return os.toLowerCase(Locale.ROOT).contains("win");
    }

    /**
     * 执行环境段：OS、execute 实际使用的 shell、命令行语法与不可用命令、编码事实。
     * Harness 的 execute 在 Windows 走 cmd.exe（LocalFilesystemWithShell），
     * 模型却常按 bash 习惯写命令，导致反复失败重试。
     */
    public static String environmentBlock(boolean cliToolEnabled, String osNameOverride, String archOverride) {
        String os = osNameOverride != null ? osNameOverride : System.getProperty("os.name", "");
        String arch = archOverride != null ? archOverride : System.getProperty("os.arch", "");
        boolean windows = windows(os);
        StringBuilder sb = new StringBuilder("\n# 执行环境（程序自动探测，所有命令必须遵守）\n");
        sb.append("- 操作系统: ").append(os.isEmpty() ? "unknown" : os);
        if (arch != null && !arch.isEmpty()) sb.append(" (").append(arch).append(')');
        sb.append('\n');
        if (!cliToolEnabled) {
            sb.append("- execute（本地 shell）当前已禁用：不要调用 shell 命令；发请求用 curl_send_request，")
                    .append("文件读写用 read_file/write_file。\n");
        } else if (windows) {
            sb.append("""
                    - execute 工具的实际 shell: cmd.exe（**不是** bash / sh / zsh / PowerShell）
                    - 命令行规则（Windows cmd）:
                      - 参数含空格用双引号；cmd 不识别单引号（'...' 会把引号原样传给程序）
                      - 环境变量写 %VAR%；命令串联用 && 或 &
                      - 常用命令: dir /b、type 文件、findstr /i "PATTERN" 文件、more、where 程序名、tasklist、netstat -ano、2>nul
                      - 不存在: ls / cat / grep / head / tail / sed / awk / export，bash 的 for..do..done、$( ) 与反引号
                      - 需要复杂逻辑时改用 python -c "..."（推荐）或 powershell -NoProfile -Command "..."
                      - curl 直接可用（curl.exe），URL 用双引号包裹；python 用 python 或 py
                    """);
        } else {
            sb.append("""
                    - execute 工具的实际 shell: sh（bash 语法可用；没有 PowerShell）
                    - 命令行规则（POSIX sh）:
                      - 参数含空格用单引号或双引号；环境变量写 $VAR 或 ${VAR}
                      - 常用命令: ls -la、cat、grep -n、head/tail、sed/awk、export VAR=...
                      - python 可能名为 python3；curl 直接可用
                    """);
        }
        sb.append("""
                - 编码: execute 的输出已按本机编码解码；写含中文的脚本/文件请用 write_file（UTF-8），不要用 shell echo 拼接中文
                - 若 execute 输出中文乱码：不要反复换命令重试；改用 python -c 把结果以 UTF-8 写入文件，再用 read_file 读取
                - 文件读写优先 read_file / write_file / edit_file / grep_files / glob_files / list_files（相对路径）；shell 只用来执行程序与脚本
                - 命令失败时先按上面的规则修正写法，不要原样重复同一条命令
                """);
        return sb.toString();
    }

    /**
     * 工具选择与失败降级段：把「实际可用/默认禁用」的工具事实写清楚，
     * 避免模型调用已屏蔽的 MCP 发包工具、或在 MCP 超时后反复重试。
     */
    public static String toolRoutingBlock(boolean cliToolEnabled, boolean enableMcp, boolean mcpSendToolsEnabled) {
        StringBuilder sb = new StringBuilder("\n# 工具选择与失败降级（重要：减少无效重试）\n");
        sb.append("- 发送 HTTP 请求（手动验证漏洞/复测）按以下优先级：\n");
        sb.append("  1) curl_send_request（插件内置直连，最可靠，优先使用）\n");
        if (cliToolEnabled) {
            sb.append("  2) execute + curl（需要自定义命令行参数、Cookie 或原始报文时）\n");
        }
        if (mcpSendToolsEnabled) {
            sb.append("  3) Burp MCP 的 http_send_request / http_send_requests_parallel / http_fuzz")
                    .append("（经常 60s 超时；超时后立即改用 1/2，不要重试同一调用）\n");
        } else {
            sb.append("  3) Burp MCP 的 http_send_request / http_send_requests_parallel / http_race 等")
                    .append("发包工具**默认已禁用**（调用会得到「工具不存在」），不要尝试\n");
        }
        if (enableMcp) {
            sb.append("- Repeater: repeater_send（整理 agent 用 organizer_send_to_repeater）\n")
                    .append("- 历史流量/站点地图: proxy_history、proxy_history_search、sitemap_query\n")
                    .append("- 扫描结果: scanner_get_all_issues、scanner_task_status\n")
                    .append("- 写发现: findings_add（正式漏洞）；资产入图用 graph_* 工具\n");
        } else {
            sb.append("- Burp MCP 当前未启用：不要调用 proxy_history / sitemap_query / repeater_send 等 MCP 工具\n");
        }
        sb.append("""
                ## 失败降级规则（硬性）
                - 任何工具调用失败或超时后，**不要原样重复**相同的工具+参数。
                  先根据错误信息修正一次（语法/参数名/路径/编码）；仍失败就换通道：
                  Burp MCP → curl_send_request → execute+curl。
                - 同一个失败调用最多重试 2 次；之后改用 python -c 或其它工具，并在回复里说明原因。
                - MCP 工具超时/报错时明确写「MCP 不可用，已改用 …」，不要静默重复调用。
                """);
        return sb.toString();
    }
}
