package com.ai.analyzer.agent.runtime;

import io.agentscope.core.message.ToolUseBlock;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 工具调用修复（执行前）：模型在不同环境/模型下常见的调用错误在这里兜底，
 * 避免一次失败调用 → 再试一轮 → 重复浪费 token 与上下文。
 *
 * <ul>
 *   <li>工具名别名：bash / sh / execute_shell_command / run_command → execute</li>
 *   <li>参数名偏差：name → technology、root/root_id 互换、camelCase ↔ snake_case、
 *       id → node_id / interface_id 等（按工具的规范参数表匹配）</li>
 *   <li>参数类型偏差：curl_send_request 的 headers 传成字符串 → 列表</li>
 *   <li>Windows 上误用 bash 命令：mkdir -p / ls / cat / export / python3 → cmd 等价写法</li>
 * </ul>
 *
 * 只做「目标参数不存在时」的搬运，绝不覆盖模型已给的规范参数。
 */
final class ToolCallRepair {

    /** 工具名别名（小写 → 规范名）。 */
    static final Map<String, String> TOOL_ALIASES = Map.ofEntries(
            Map.entry("bash", "execute"),
            Map.entry("sh", "execute"),
            Map.entry("shell", "execute"),
            Map.entry("cmd", "execute"),
            Map.entry("run_command", "execute"),
            Map.entry("run_shell", "execute"),
            Map.entry("shell_command", "execute"),
            Map.entry("execute_shell_command", "execute"),
            Map.entry("execute_command", "execute"),
            Map.entry("command", "execute"),
            Map.entry("read", "read_file"),
            Map.entry("readfile", "read_file"),
            Map.entry("write", "write_file"),
            Map.entry("writefile", "write_file"),
            Map.entry("edit", "edit_file"),
            Map.entry("search_files", "grep_files"),
            Map.entry("grep", "grep_files"),
            Map.entry("find_files", "glob_files")
    );

    /** 每个工具的规范参数集合（用于 camelCase ↔ snake_case 及去下划线匹配）。 */
    private static final Map<String, Set<String>> TOOL_PARAMS = Map.ofEntries(
            Map.entry("execute", Set.of("command", "working_directory", "timeout")),
            Map.entry("read_file", Set.of("path", "offset", "limit", "char_offset", "max_chars")),
            Map.entry("write_file", Set.of("path", "content")),
            Map.entry("edit_file", Set.of("path", "old_string", "new_string", "replace_all")),
            Map.entry("grep_files", Set.of("pattern", "path", "glob", "limit")),
            Map.entry("glob_files", Set.of("pattern", "path", "limit")),
            Map.entry("list_files", Set.of("path")),
            Map.entry("curl_send_request", Set.of("url", "method", "headers", "body", "timeoutSeconds")),
            Map.entry("graph_get_root", Set.of("origin")),
            Map.entry("graph_overview", Set.of("root_id")),
            Map.entry("graph_get_subgraph", Set.of("node_id", "depth", "relation_types", "include_inferred")),
            Map.entry("graph_find_interfaces", Set.of("root_id", "keyword", "module", "entity")),
            Map.entry("graph_get_interface", Set.of("interface_id")),
            Map.entry("graph_upsert_observation", Set.of("type", "name", "root", "source")),
            Map.entry("graph_add_hypothesis", Set.of("subject_node_id", "relation", "target_type", "target_name", "confidence", "reason")),
            Map.entry("graph_confirm_hypothesis", Set.of("edge_id", "evidence", "source")),
            Map.entry("graph_reject_hypothesis", Set.of("edge_id")),
            Map.entry("graph_upsert_fingerprint", Set.of("technology", "root", "interface_id", "category", "version", "evidence", "confidence")),
            Map.entry("graph_add_feature", Set.of("feature", "root", "interface_id", "vuln_class", "evidence", "confidence")),
            Map.entry("graph_add_backend_hypothesis", Set.of("hypothesis", "root", "interface_id", "evidence", "confidence")),
            Map.entry("graph_add_note", Set.of("content", "root", "node_id", "kind")),
            Map.entry("graph_get_notes", Set.of("root_id", "since_version")),
            Map.entry("graph_assess_node", Set.of("node_id", "priority", "assessment", "next_step")),
            Map.entry("graph_record_analysis_fact", Set.of("method", "url", "summary"))
    );

    /** 语义别名（归一化后仍不同名的常见误用）：工具 → 别名 → 规范名。 */
    private static final Map<String, Map<String, String>> SEMANTIC_ALIASES = Map.ofEntries(
            Map.entry("execute", Map.of("cmd", "command", "command_line", "command",
                    "script", "command", "cwd", "working_directory", "workdir", "working_directory",
                    "work_dir", "working_directory", "dir", "working_directory")),
            Map.entry("curl_send_request", Map.of("timeout", "timeoutSeconds",
                    "timeout_seconds", "timeoutSeconds", "header", "headers", "data", "body")),
            Map.entry("graph_get_root", Map.of("root", "origin", "root_id", "origin",
                    "url", "origin", "target", "origin")),
            Map.entry("graph_overview", Map.of("root", "root_id", "origin", "root_id",
                    "url", "root_id", "target", "root_id")),
            Map.entry("graph_find_interfaces", Map.of("root", "root_id", "origin", "root_id",
                    "url", "root_id", "q", "keyword")),
            Map.entry("graph_get_notes", Map.of("root", "root_id", "origin", "root_id",
                    "url", "root_id", "sinceVersion", "since_version")),
            Map.entry("graph_get_subgraph", Map.of("id", "node_id", "node", "node_id",
                    "interface_id", "node_id", "nodeId", "node_id")),
            Map.entry("graph_get_interface", Map.of("id", "interface_id", "node_id", "interface_id",
                    "nodeId", "interface_id")),
            Map.entry("graph_assess_node", Map.of("id", "node_id", "nodeId", "node_id",
                    "summary", "assessment")),
            Map.entry("graph_upsert_observation", Map.of("node_type", "type", "root_id", "root",
                    "node_name", "name")),
            Map.entry("graph_upsert_fingerprint", Map.of("name", "technology", "tech", "technology",
                    "technology_name", "technology", "root_id", "root", "interfaceId", "interface_id")),
            Map.entry("graph_add_feature", Map.of("name", "feature", "root_id", "root",
                    "interfaceId", "interface_id", "vulnClass", "vuln_class")),
            Map.entry("graph_add_backend_hypothesis", Map.of("backend", "hypothesis", "root_id", "root",
                    "interfaceId", "interface_id")),
            Map.entry("graph_add_note", Map.of("note", "content", "root_id", "root",
                    "nodeId", "node_id", "node", "node_id")),
            Map.entry("graph_confirm_hypothesis", Map.of("hypothesis_id", "edge_id", "id", "edge_id")),
            Map.entry("graph_reject_hypothesis", Map.of("hypothesis_id", "edge_id", "id", "edge_id")),
            Map.entry("graph_add_hypothesis", Map.of("subject_id", "subject_node_id",
                    "target", "target_name", "type", "target_type")),
            Map.entry("graph_record_analysis_fact", Map.of("root", "url", "target", "url"))
    );

    private static final Set<String> FINGERPRINT_CATEGORIES =
            Set.of("frontend", "backend", "server", "middleware", "library");

    private ToolCallRepair() {
    }

    static boolean windows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    static List<ToolUseBlock> repairAll(List<ToolUseBlock> calls, Consumer<String> log) {
        if (calls == null || calls.isEmpty()) return calls;
        List<ToolUseBlock> out = null;
        for (int i = 0; i < calls.size(); i++) {
            ToolUseBlock fixed = repair(calls.get(i), log);
            if (fixed != calls.get(i)) {
                if (out == null) out = new ArrayList<>(calls);
                out.set(i, fixed);
            }
        }
        return out == null ? calls : out;
    }

    /** 修复单个调用；无改动时原样返回（引用相等，供上层判断是否需要重建 ActingInput）。 */
    static ToolUseBlock repair(ToolUseBlock call, Consumer<String> log) {
        if (call == null) return call;
        try {
            String name = call.getName() == null ? "" : call.getName().trim();
            Map<String, Object> input = call.getInput();
            if (input == null) input = Map.of();
            Map<String, Object> out = new LinkedHashMap<>(input);
            List<String> notes = new ArrayList<>();

            if (call.hasMalformedArguments()) {
                notes.add("参数 JSON 解析失败（malformed arguments）");
            }

            String canonical = TOOL_ALIASES.get(name.toLowerCase(Locale.ROOT));
            if (canonical != null && !canonical.equals(name)) {
                notes.add("工具名 " + name + " → " + canonical);
                name = canonical;
            }

            applyParamAliases(name, out, notes);
            if ("curl_send_request".equals(name)) {
                coerceCurlHeaders(out, notes);
                normalizeCurlUrlAndMethod(out, notes);
            }
            if ("execute".equals(name)) {
                dropAbsoluteWorkingDirectory(out, notes);
            }
            if ("execute".equals(name) && windows()) {
                Object cmd = out.get("command");
                if (cmd instanceof String s) {
                    String translated = translateForWindowsCmd(s);
                    if (translated != null) {
                        out.put("command", translated);
                        notes.add("bash 语法已转换为 cmd: " + firstLine(s) + " → " + firstLine(translated));
                    }
                }
            }

            if (notes.isEmpty()) return call;
            if (log != null) {
                log.accept("工具调用修复: " + name + " — " + String.join("；", notes));
            }
            return ToolUseBlock.builder()
                    .id(call.getId())
                    .name(name)
                    .input(out)
                    .content(call.getContent())
                    .metadata(call.getMetadata())
                    .state(call.getState())
                    .build();
        } catch (Exception e) {
            // 修复逻辑绝不能让工具调用链路失败：原样返回，交给正常执行
            return call;
        }
    }

    private static void applyParamAliases(String tool, Map<String, Object> out, List<String> notes) {
        // 1) camelCase ↔ snake_case / 去下划线匹配：只搬运，不覆盖
        Set<String> params = TOOL_PARAMS.get(tool);
        if (params != null && !out.isEmpty()) {
            for (String key : new ArrayList<>(out.keySet())) {
                if (params.contains(key)) continue;
                String target = matchParam(params, key);
                if (target != null && !out.containsKey(target)) {
                    out.put(target, out.remove(key));
                    notes.add("参数 " + key + " → " + target);
                }
            }
        }
        // 2) 语义别名（root/root_id、id/node_id 等）
        Map<String, String> aliases = SEMANTIC_ALIASES.get(tool);
        if (aliases != null) {
            for (Map.Entry<String, String> e : aliases.entrySet()) {
                String from = e.getKey();
                String to = e.getValue();
                if (out.containsKey(from) && !out.containsKey(to)) {
                    out.put(to, out.remove(from));
                    notes.add("参数 " + from + " → " + to);
                }
            }
        }
        // 3) 指纹的 type 字段：值是分类名时映射到 category；值为 TECHNOLOGY 时丢弃
        if ("graph_upsert_fingerprint".equals(tool) && out.containsKey("type")) {
            Object v = out.get("type");
            String sv = v == null ? "" : String.valueOf(v).trim().toLowerCase(Locale.ROOT);
            if (FINGERPRINT_CATEGORIES.contains(sv)) {
                if (!out.containsKey("category")) {
                    out.put("category", sv);
                    notes.add("参数 type → category");
                }
                out.remove("type");
            } else if ("technology".equals(sv)) {
                out.remove("type");
                notes.add("丢弃多余参数 type=TECHNOLOGY");
            }
        }
    }

    /** 规范参数模糊匹配：忽略大小写/下划线后相等。 */
    private static String matchParam(Set<String> params, String key) {
        String nk = normalizeKey(key);
        for (String p : params) {
            if (normalizeKey(p).equals(nk)) return p;
        }
        return null;
    }

    private static String normalizeKey(String k) {
        StringBuilder sb = new StringBuilder(k.length());
        for (int i = 0; i < k.length(); i++) {
            char ch = k.charAt(i);
            if (Character.isLetterOrDigit(ch)) sb.append(Character.toLowerCase(ch));
        }
        return sb.toString();
    }

    /** curl_send_request：URL 缺协议时补 https://；method 小写转大写。 */
    private static void normalizeCurlUrlAndMethod(Map<String, Object> out, List<String> notes) {
        Object url = out.get("url");
        if (url instanceof String s) {
            String u = s.trim();
            if (!u.isEmpty() && !u.contains("://") && !u.startsWith("//")) {
                out.put("url", "https://" + u);
                notes.add("url 缺少协议，已补 https://: " + u);
            }
        }
        Object method = out.get("method");
        if (method instanceof String m) {
            String upper = m.trim().toUpperCase(Locale.ROOT);
            if (!upper.isEmpty() && !upper.equals(m)) {
                out.put("method", upper);
                notes.add("method 转大写: " + m + " → " + upper);
            }
        }
    }

    /**
     * execute 的 working_directory 只允许工作区内的相对路径；
     * 模型常传绝对路径（Windows 盘符或 /开头）导致必失败。这里丢弃该参数，
     * 命令按默认工作区执行（命令内部自带 cd 时行为不变）。
     */
    private static void dropAbsoluteWorkingDirectory(Map<String, Object> out, List<String> notes) {
        Object wd = out.get("working_directory");
        if (!(wd instanceof String s) || s.isBlank()) return;
        String v = s.trim();
        boolean absolute = v.startsWith("/") || v.startsWith("\\") || v.matches("^[A-Za-z]:[\\\\/].*");
        if (absolute) {
            out.remove("working_directory");
            notes.add("丢弃绝对路径 working_directory（只允许工作区相对路径）: " + v);
        }
    }

    /** headers 允许传字符串：单值、逗号/换行分隔或 JSON 数组片段 → List<String>。 */
    private static void coerceCurlHeaders(Map<String, Object> out, List<String> notes) {
        Object headers = out.get("headers");
        if (!(headers instanceof String s) || s.isBlank()) return;
        String trimmed = s.trim();
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1);
        }
        List<String> list = new ArrayList<>();
        for (String part : trimmed.split("[,\\n]")) {
            String h = part.trim();
            if (h.startsWith("\"") && h.endsWith("\"") && h.length() >= 2) {
                h = h.substring(1, h.length() - 1);
            }
            if (!h.isEmpty()) list.add(h);
        }
        if (!list.isEmpty()) {
            out.put("headers", list);
            notes.add("headers 字符串 → 列表(" + list.size() + ")");
        }
    }

    /**
     * Windows 上把常见的 bash 命令转成 cmd 等价写法。保守策略：
     * 只转换行首/&& 后的简单命令；含管道、重定向、引号不确定时不动。
     * 返回 null 表示无需/无法转换。
     */
    static String translateForWindowsCmd(String cmd) {
        if (cmd == null || cmd.isBlank()) return null;
        // 含管道或 2>&1 时保守跳过（python -c 等复杂命令不碰）
        if (cmd.contains("|") || cmd.contains(">&")) return null;
        String out = cmd;
        out = out.replaceAll("(?i)(^|&&\\s*|&\\s*)python3(?=\\s|$)", "$1python");
        out = out.replaceAll("(?i)(^|&&\\s*|&\\s*)mkdir\\s+-p\\s+([^&\\s]+)",
                "$1if not exist \"$2\" mkdir \"$2\"");
        out = out.replaceAll("(?i)(^|&&\\s*|&\\s*)export\\s+([A-Za-z_][A-Za-z0-9_]*)=([^&\\s]+)",
                "$1set $2=$3");
        out = out.replaceAll("(?i)(^|&&\\s*|&\\s*)touch\\s+([^&\\s]+)",
                "$1type nul > \"$2\"");
        // 行尾独立 ls / ls -la → dir
        out = out.replaceAll("(?i)(^|&&\\s*|&\\s*)ls(\\s+-[A-Za-z]+)?\\s*$", "$1dir");
        // 行尾独立 cat file → type file
        out = out.replaceAll("(?i)(^|&&\\s*|&\\s*)cat\\s+([^&\\s\"']+)\\s*$", "$1type \"$2\"");
        // curl 单引号 URL → 双引号（仅当整个命令没有双引号）
        if (out.matches("(?is)^\\s*curl\\b.*") && !out.contains("\"")) {
            out = out.replace('\'', '"');
        }
        return out.equals(cmd) ? null : out;
    }

    private static String firstLine(String s) {
        if (s == null) return "";
        int idx = s.indexOf('\n');
        String one = idx >= 0 ? s.substring(0, idx) : s;
        return one.length() > 120 ? one.substring(0, 120) + "…" : one;
    }
}
