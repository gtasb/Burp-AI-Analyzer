package com.ai.analyzer.agent.runtime;

import io.agentscope.core.message.ToolUseBlock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 工具调用修复（执行前兜底）：工具名别名、参数名偏差、headers 字符串、
 * Windows 上的 bash 语法。目标：把「失败一次→再试一轮」的浪费挡在执行之前。
 */
@DisplayName("ToolCallRepair - 工具调用修复")
class ToolCallRepairTest {

    @Test
    @DisplayName("bash_alias_becomes_execute_with_command_param")
    void shellAlias() {
        ToolUseBlock call = block("bash", Map.of("cmd", "dir"));
        List<String> logs = new ArrayList<>();
        ToolUseBlock fixed = ToolCallRepair.repair(call, logs::add);
        assertThat(fixed.getName()).isEqualTo("execute");
        assertThat(fixed.getInput()).containsEntry("command", "dir").doesNotContainKey("cmd");
        assertThat(logs).anyMatch(s -> s.contains("bash"));
    }

    @Test
    @DisplayName("fingerprint_name_maps_to_technology_and_type_dropped")
    void fingerprintNameAlias() {
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("root", "https://a.example:443");
        in.put("name", "nginx");
        in.put("type", "TECHNOLOGY");
        in.put("evidence", "Server: nginx");
        ToolUseBlock fixed = ToolCallRepair.repair(block("graph_upsert_fingerprint", in), null);
        assertThat(fixed.getInput())
                .containsEntry("technology", "nginx")
                .doesNotContainKey("name")
                .doesNotContainKey("type");
    }

    @Test
    @DisplayName("fingerprint_type_category_maps_to_category")
    void fingerprintCategory() {
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("name", "Vue");
        in.put("type", "frontend");
        ToolUseBlock fixed = ToolCallRepair.repair(block("graph_upsert_fingerprint", in), null);
        assertThat(fixed.getInput())
                .containsEntry("technology", "Vue")
                .containsEntry("category", "frontend")
                .doesNotContainKey("type");
    }

    @Test
    @DisplayName("existing_technology_is_never_overwritten")
    void noOverwrite() {
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("technology", "Nginx");
        in.put("name", "ignored");
        ToolUseBlock fixed = ToolCallRepair.repair(block("graph_upsert_fingerprint", in), null);
        assertThat(fixed.getInput()).containsEntry("technology", "Nginx");
    }

    @Test
    @DisplayName("graph_root_param_aliases")
    void rootAliases() {
        ToolUseBlock overview = ToolCallRepair.repair(
                block("graph_overview", Map.of("root", "https://a.example:443")), null);
        assertThat(overview.getInput()).containsEntry("root_id", "https://a.example:443");

        ToolUseBlock root = ToolCallRepair.repair(
                block("graph_get_root", Map.of("root_id", "https://a.example:443")), null);
        assertThat(root.getInput()).containsEntry("origin", "https://a.example:443");

        ToolUseBlock sub = ToolCallRepair.repair(
                block("graph_get_subgraph", Map.of("id", 12)), null);
        assertThat(sub.getInput()).containsEntry("node_id", 12);
    }

    @Test
    @DisplayName("camel_case_param_matches_snake_case")
    void camelSnake() {
        ToolUseBlock curl = ToolCallRepair.repair(
                block("curl_send_request", Map.of("url", "https://a/", "timeout_seconds", 10)), null);
        assertThat(curl.getInput()).containsEntry("timeoutSeconds", 10);

        ToolUseBlock notes = ToolCallRepair.repair(
                block("graph_get_notes", Map.of("root_id", "https://a", "sinceVersion", 3)), null);
        assertThat(notes.getInput()).containsEntry("since_version", 3);
    }

    @Test
    @DisplayName("curl_headers_string_becomes_list")
    void headersCoercion() {
        ToolUseBlock curl = ToolCallRepair.repair(
                block("curl_send_request", Map.of(
                        "url", "https://a/",
                        "headers", "Cookie: a=1\nX-Test: 2")), null);
        @SuppressWarnings("unchecked")
        List<String> headers = (List<String>) curl.getInput().get("headers");
        assertThat(headers).containsExactly("Cookie: a=1", "X-Test: 2");
    }

    @Test
    @DisplayName("curl_url_and_method_normalized")
    void curlUrlAndMethod() {
        ToolUseBlock fixed = ToolCallRepair.repair(
                block("curl_send_request", Map.of("url", "example.com/api", "method", "get")), null);
        assertThat(fixed.getInput())
                .containsEntry("url", "https://example.com/api")
                .containsEntry("method", "GET");
        // 已有协议不动
        ToolUseBlock keep = ToolCallRepair.repair(
                block("curl_send_request", Map.of("url", "http://a/")), null);
        assertThat(keep.getInput()).containsEntry("url", "http://a/");
    }

    @Test
    @DisplayName("execute_drops_absolute_working_directory")
    void absoluteWorkdirDropped() {
        ToolUseBlock fixed = ToolCallRepair.repair(
                block("execute", Map.of("command", "dir",
                        "working_directory", "D:\\work\\x")), null);
        assertThat(fixed.getInput()).doesNotContainKey("working_directory");

        ToolUseBlock keep = ToolCallRepair.repair(
                block("execute", Map.of("command", "dir", "working_directory", "sub/dir")), null);
        assertThat(keep.getInput()).containsEntry("working_directory", "sub/dir");
    }

    @Test
    @DisplayName("windows_bash_translation_mkdir_ls_cat_python3")
    void windowsTranslation() {
        assertThat(ToolCallRepair.translateForWindowsCmd("mkdir -p js && cd js && ls -la"))
                .isEqualTo("if not exist \"js\" mkdir \"js\" && cd js && dir");
        assertThat(ToolCallRepair.translateForWindowsCmd("python3 -V"))
                .isEqualTo("python -V");
        assertThat(ToolCallRepair.translateForWindowsCmd("cat a.txt"))
                .isEqualTo("type \"a.txt\"");
        assertThat(ToolCallRepair.translateForWindowsCmd("export TOKEN=abc"))
                .isEqualTo("set TOKEN=abc");
        // 已经是 cmd 写法：不改
        assertThat(ToolCallRepair.translateForWindowsCmd("dir /b")).isNull();
        // 含管道：保守不动
        assertThat(ToolCallRepair.translateForWindowsCmd("cat a.txt | findstr x")).isNull();
    }

    @Test
    @DisplayName("canonical_call_returns_same_instance")
    void unchangedIdentity() {
        ToolUseBlock call = block("graph_overview", Map.of("root_id", "https://a"));
        assertThat(ToolCallRepair.repair(call, null)).isSameAs(call);
    }

    @Test
    @DisplayName("repairAll_only_rebuilds_when_needed")
    void repairAllKeepsListWhenClean() {
        List<ToolUseBlock> calls = List.of(
                block("graph_overview", Map.of("root_id", "https://a")),
                block("execute", Map.of("command", "dir")));
        assertThat(ToolCallRepair.repairAll(calls, null)).isSameAs(calls);
    }

    private static ToolUseBlock block(String name, Map<String, Object> input) {
        return ToolUseBlock.builder().id("id-" + name).name(name).input(input).build();
    }
}
