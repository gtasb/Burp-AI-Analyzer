package com.ai.analyzer.project;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 项目元数据，不可变；修改经由 {@link ProjectManager}。
 *
 * @param scope 目标范围，每项为 host 或 {@code *.example.com}（同时匹配 example.com 本身）；空表示不限制
 */
public record Project(String id, String name, String description, List<String> scope,
                      long createdAt, long updatedAt) {

    public static final String DEFAULT_ID = "default";

    public Project {
        name = name == null || name.isBlank() ? id : name.trim();
        description = description == null ? "" : description.trim();
        scope = normalizeScope(scope);
    }

    public boolean isDefault() {
        return DEFAULT_ID.equals(id);
    }

    /** host 是否属于本项目范围；范围为空时一律视为在范围内。 */
    public boolean inScope(String host) {
        if (scope.isEmpty()) return true;
        if (host == null || host.isBlank()) return false;
        String h = unbracket(host.trim().toLowerCase(Locale.ROOT));
        for (String pattern : scope) {
            if (pattern.startsWith("*.")) {
                String base = pattern.substring(2);
                if (h.equals(base) || h.endsWith("." + base)) return true;
            } else if (h.equals(pattern)) {
                return true;
            }
        }
        return false;
    }

    /** IPv6 统一为不带方括号的形式。 */
    private static String unbracket(String h) {
        return h.startsWith("[") && h.endsWith("]") ? h.substring(1, h.length() - 1) : h;
    }

    private static List<String> normalizeScope(List<String> raw) {
        List<String> out = new ArrayList<>();
        if (raw != null) {
            for (String item : raw) {
                if (item == null) continue;
                // 容忍用户直接粘贴 URL / host:port
                String s = item.trim().toLowerCase(Locale.ROOT).replaceFirst("^[a-z][a-z0-9+.-]*://", "");
                s = s.replaceFirst("[/?#].*$", "").replaceFirst("^.*@", "");
                if (s.startsWith("[") || s.indexOf(':') == s.lastIndexOf(':')) s = s.replaceFirst(":\\d+$", "");
                s = unbracket(s);
                if (!s.isEmpty() && !s.equals("*.") && !out.contains(s)) out.add(s);
            }
        }
        return List.copyOf(out);
    }

    @Override
    public String toString() {
        return name;
    }
}
