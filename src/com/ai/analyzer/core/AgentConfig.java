package com.ai.analyzer.core;

import java.io.File;
import java.util.Collections;
import java.util.List;

import lombok.Getter;
import lombok.Setter;

/**
 * Agent 配置数据类
 * 集中管理 AgentApiClient 的所有配置项
 */
@Getter
@Setter
public class AgentConfig {
    
    // ========== API 基础配置 ==========
    private String apiKey = "";
    private String apiUrl = "https://dashscope.aliyuncs.com/api/v1";
    private String model = "qwen-max";
    private ApiProvider apiProvider = ApiProvider.DASHSCOPE;
    
    // ========== 模型功能配置 ==========
    private boolean enableSearch = false;
    private String customParameters = "";
    private String maxTokens = "";
    /** 模型思考强度：""（默认/不发送）/ low / medium / high */
    private String thinkingEffort = "";
    
    // ========== MCP 配置 ==========
    private boolean enableMcp = false;
    /** false = 屏蔽 Burp MCP 发包工具（http_send_request 系列默认不可见） */
    private boolean enableBurpMcpSendTools = false;
    private String burpMcpUrl = "http://127.0.0.1:9876/";
    private String burpMcpAuthorization = "";

    private boolean enableRagMcp = false;
    private String ragMcpUrl = "";
    private String ragMcpDocumentsPath = "";

    private boolean enableChromeMcp = false;
    private String chromeMcpUrl = "";

    // 自定义 MCP 服务器配置（简版数组 JSON）
    private String customMcpConfigJson = "";
    private List<com.ai.analyzer.agent.mcpclient.CustomMcpConfig> customMcpConfigs = Collections.emptyList();
    
    // ========== 联网搜索配置 ==========
    private String searchMode = "enableSearch"; // "enableSearch" | "tavily" | "google" | "duckduckgo" | "off"
    private String tavilyApiKey = "";
    private String tavilyBaseUrl = "https://api.tavily.com/search";
    private String googleSearchApiKey = "";
    private String googleSearchCsi = "";
    
    // ========== 扩展功能配置 ==========
    private boolean enableFileSystemAccess = false;
    private boolean enableSkills = false;
    private String skillsDirectoryPath = "";
    private boolean enableCliTool = false;
    private String cliWhitelist = "";
    private String cliToolPrompt = "";
    private String workplaceDirectoryPath = "";
    private String customSystemPrompt = "";
    private boolean enablePlanMode = false;
    
    /**
     * API 提供者类型枚举
     */
    public enum ApiProvider {
        DASHSCOPE("DashScope"),
        OPENAI_COMPATIBLE("OpenAI兼容"),
        ANTHROPIC("Anthropic兼容"),
        /** OpenCode Go 套餐（opencode.ai/zen/go）：OpenAI chat 协议 + 网关校验头
         *  （x-opencode-session 每会话稳定 ID + User-Agent；缺 session 直接 400 MissingSessionID） */
        OPENCODE_GO("OpenCode Go"),
        /** OpenCode 匿名免费通道（官方 free tier）：无需 API Key，凭证固定 Bearer public，
         *  端点 /inference/v1；仅 free 模型可用，免费额度按出口 IP 限制（建议挂代理）。 */
        OPENCODE_ANON("OpenCode 匿名(免费)");

        private final String displayName;

        ApiProvider(String displayName) {
            this.displayName = displayName;
        }

        public String getDisplayName() {
            return displayName;
        }

        public static ApiProvider fromDisplayName(String displayName) {
            for (ApiProvider provider : values()) {
                if (provider.displayName.equals(displayName)) {
                    return provider;
                }
            }
            return DASHSCOPE; // 默认
        }

        /** 保存的旧值兼容：URL 指向 opencode.ai 时视为 OpenCode Go。 */
        public static ApiProvider normalize(ApiProvider provider, String apiUrl) {
            if (provider == OPENCODE_GO) return OPENCODE_GO;
            if (provider == OPENCODE_ANON) return OPENCODE_ANON;
            if (provider == OPENAI_COMPATIBLE
                    && apiUrl != null && apiUrl.toLowerCase(java.util.Locale.ROOT).contains("opencode.ai")) {
                // /inference 路径属于匿名通道，/zen/go 属于 Go 套餐
                String u = apiUrl.toLowerCase(java.util.Locale.ROOT);
                return u.contains("/inference") ? OPENCODE_ANON : OPENCODE_GO;
            }
            return provider;
        }
    }
    
    /**
     * 默认构造函数
     */
    public AgentConfig() {
    }
    /**
     * 检查配置是否有效（至少需要 API Key；OpenCode 匿名通道例外——凭证固定 public）
     */
    public boolean isValid() {
        if (apiProvider == ApiProvider.OPENCODE_ANON) return true;
        return apiKey != null && !apiKey.trim().isEmpty();
    }
    
    /**
     * 检查是否启用了任何 MCP
     */
    public boolean hasAnyMcpEnabled() {
        if (enableMcp || enableRagMcp || enableChromeMcp) return true;
        if (customMcpConfigs == null || customMcpConfigs.isEmpty()) return false;
        return customMcpConfigs.stream()
                .anyMatch(c -> c.isEnabled() && c.isValid());
    }
    
    /**
     * 获取有效的 Burp MCP URL
     */
    public String getEffectiveBurpMcpUrl() {
        return (burpMcpUrl != null && !burpMcpUrl.trim().isEmpty()) 
            ? burpMcpUrl.trim() 
            : "http://127.0.0.1:9876/";
    }

    public String getEffectiveBurpMcpAuthorization() {
        return burpMcpAuthorization != null ? burpMcpAuthorization.trim() : "";
    }
    
    /**
     * 检查 RAG 文档路径是否配置
     */
    public boolean hasRagDocumentsPath() {
        String path = getEffectiveRagDocumentsPath();
        return path != null && !path.trim().isEmpty();
    }

    public String getEffectiveRagDocumentsPath() {
        if (workplaceDirectoryPath != null && !workplaceDirectoryPath.trim().isEmpty()) {
            return new File(workplaceDirectoryPath.trim(), "rag").getAbsolutePath();
        }
        return ragMcpDocumentsPath != null ? ragMcpDocumentsPath.trim() : "";
    }

    public String getEffectivePythonWorkingDirectoryPath() {
        if (workplaceDirectoryPath != null && !workplaceDirectoryPath.trim().isEmpty()) {
            return new File(workplaceDirectoryPath.trim(), "python-workdir").getAbsolutePath();
        }
        return "";
    }
    
    /**
     * 检查 Chrome MCP URL 是否配置
     */
    public boolean hasChromeMcpUrl() {
        return chromeMcpUrl != null && !chromeMcpUrl.trim().isEmpty();
    }

    public String getCustomMcpConfigJson() { return customMcpConfigJson != null ? customMcpConfigJson : ""; }
    public void setCustomMcpConfigJson(String v) {
        this.customMcpConfigJson = v != null ? v : "";
        this.customMcpConfigs = parseCustomMcpConfigs(this.customMcpConfigJson);
    }

    public List<com.ai.analyzer.agent.mcpclient.CustomMcpConfig> getCustomMcpConfigs() {
        return customMcpConfigs != null ? customMcpConfigs : Collections.emptyList();
    }

    private static List<com.ai.analyzer.agent.mcpclient.CustomMcpConfig> parseCustomMcpConfigs(String json) {
        if (json == null || json.trim().isEmpty()) return Collections.emptyList();
        try {
            return com.ai.analyzer.agent.mcpclient.CustomMcpConfigParser.parse(json);
        } catch (Exception e) {
            // 静默丢配置会让用户以为 MCP 生效了；至少留一条日志可查
            com.ai.analyzer.util.AppLogBuffer.info("AgentConfig",
                    "自定义 MCP 配置解析失败，已忽略全部配置: " + e.getMessage());
            return Collections.emptyList();
        }
    }
    
    /**
     * 是否通过模型参数启用搜索（仅DashScope有效）
     */
    public boolean isModelSearchEnabled() {
        return enableSearch && "enableSearch".equals(searchMode);
    }

    /**
     * 是否通过Tavily工具启用搜索
     */
    public boolean isTavilySearchEnabled() {
        return enableSearch && "tavily".equals(searchMode)
                && tavilyApiKey != null && !tavilyApiKey.trim().isEmpty();
    }

    public boolean isGoogleSearchEnabled() {
        return enableSearch && "google".equals(searchMode)
                && googleSearchApiKey != null && !googleSearchApiKey.trim().isEmpty()
                && googleSearchCsi != null && !googleSearchCsi.trim().isEmpty();
    }

    public boolean isDuckDuckGoSearchEnabled() {
        return enableSearch && "duckduckgo".equals(searchMode);
    }

    public String getApiKey() { return apiKey; }
    public void setApiKey(String apiKey) { this.apiKey = apiKey != null ? apiKey : ""; }
    public String getApiUrl() { return apiUrl; }
    public void setApiUrl(String apiUrl) { this.apiUrl = apiUrl != null ? apiUrl : ""; }
    public String getModel() { return model; }
    public void setModel(String model) { this.model = model != null ? model : ""; }
    public ApiProvider getApiProvider() { return apiProvider; }
    public void setApiProvider(ApiProvider apiProvider) { this.apiProvider = apiProvider != null ? apiProvider : ApiProvider.DASHSCOPE; }
    public boolean isEnableSearch() { return enableSearch; }
    public void setEnableSearch(boolean enableSearch) { this.enableSearch = enableSearch; }
    public String getCustomParameters() { return customParameters; }
    public void setCustomParameters(String customParameters) { this.customParameters = customParameters != null ? customParameters : ""; }
    public String getMaxTokens() { return maxTokens != null ? maxTokens : ""; }
    public void setMaxTokens(String maxTokens) { this.maxTokens = maxTokens != null ? maxTokens : ""; }
    public String getThinkingEffort() { return thinkingEffort != null ? thinkingEffort : ""; }
    public void setThinkingEffort(String v) { this.thinkingEffort = v != null ? v : ""; }
    public boolean isEnableMcp() { return enableMcp; }
    public void setEnableMcp(boolean enableMcp) { this.enableMcp = enableMcp; }
    public boolean isEnableBurpMcpSendTools() { return enableBurpMcpSendTools; }
    public void setEnableBurpMcpSendTools(boolean v) { this.enableBurpMcpSendTools = v; }
    public String getBurpMcpUrl() { return burpMcpUrl; }
    public void setBurpMcpUrl(String burpMcpUrl) { this.burpMcpUrl = burpMcpUrl != null ? burpMcpUrl : ""; }
    public boolean isEnableRagMcp() { return enableRagMcp; }
    public void setEnableRagMcp(boolean enableRagMcp) { this.enableRagMcp = enableRagMcp; }
    public String getRagMcpUrl() { return ragMcpUrl; }
    public void setRagMcpUrl(String ragMcpUrl) { this.ragMcpUrl = ragMcpUrl != null ? ragMcpUrl : ""; }
    public String getRagMcpDocumentsPath() { return ragMcpDocumentsPath; }
    public void setRagMcpDocumentsPath(String ragMcpDocumentsPath) { this.ragMcpDocumentsPath = ragMcpDocumentsPath != null ? ragMcpDocumentsPath : ""; }
    public boolean isEnableChromeMcp() { return enableChromeMcp; }
    public void setEnableChromeMcp(boolean enableChromeMcp) { this.enableChromeMcp = enableChromeMcp; }
    public String getChromeMcpUrl() { return chromeMcpUrl; }
    public void setChromeMcpUrl(String chromeMcpUrl) { this.chromeMcpUrl = chromeMcpUrl != null ? chromeMcpUrl : ""; }
    public String getSearchMode() { return searchMode; }
    public void setSearchMode(String searchMode) { this.searchMode = searchMode != null ? searchMode : "enableSearch"; }
    public String getTavilyApiKey() { return tavilyApiKey; }
    public void setTavilyApiKey(String tavilyApiKey) { this.tavilyApiKey = tavilyApiKey != null ? tavilyApiKey : ""; }
    public String getTavilyBaseUrl() { return tavilyBaseUrl; }
    public void setTavilyBaseUrl(String tavilyBaseUrl) { this.tavilyBaseUrl = (tavilyBaseUrl == null || tavilyBaseUrl.isBlank()) ? "https://api.tavily.com/search" : tavilyBaseUrl; }
    public String getBurpMcpAuthorization() { return burpMcpAuthorization; }
    public void setBurpMcpAuthorization(String burpMcpAuthorization) { this.burpMcpAuthorization = burpMcpAuthorization != null ? burpMcpAuthorization : ""; }
    public String getGoogleSearchApiKey() { return googleSearchApiKey; }
    public void setGoogleSearchApiKey(String googleSearchApiKey) { this.googleSearchApiKey = googleSearchApiKey != null ? googleSearchApiKey : ""; }
    public String getGoogleSearchCsi() { return googleSearchCsi; }
    public void setGoogleSearchCsi(String googleSearchCsi) { this.googleSearchCsi = googleSearchCsi != null ? googleSearchCsi : ""; }
    public boolean isEnableFileSystemAccess() { return enableFileSystemAccess; }
    public void setEnableFileSystemAccess(boolean enableFileSystemAccess) { this.enableFileSystemAccess = enableFileSystemAccess; }
    public boolean isEnableSkills() { return enableSkills; }
    public void setEnableSkills(boolean enableSkills) { this.enableSkills = enableSkills; }
    public String getSkillsDirectoryPath() { return skillsDirectoryPath != null ? skillsDirectoryPath : ""; }
    public void setSkillsDirectoryPath(String skillsDirectoryPath) { this.skillsDirectoryPath = skillsDirectoryPath != null ? skillsDirectoryPath : ""; }
    public boolean isEnableCliTool() { return enableCliTool; }
    public void setEnableCliTool(boolean enableCliTool) { this.enableCliTool = enableCliTool; }

    /** 文件沙箱：true=限制在工作区/project 根内；false=文件工具可读写任意路径（默认关闭） */
    private boolean enableFileSystemSandbox = false;
    /** 主动分析 Agent 的 ReAct 循环单轮上限（必须 > 0），默认 60 */
    private int activeMaxIters = com.ai.analyzer.agent.runtime.AgentScopeAgentRuntime.DEFAULT_MAX_ITERS;
    public boolean isEnableFileSystemSandbox() { return enableFileSystemSandbox; }
    public void setEnableFileSystemSandbox(boolean v) { this.enableFileSystemSandbox = v; }
    public int getActiveMaxIters() { return activeMaxIters; }
    public void setActiveMaxIters(int v) { this.activeMaxIters = v; }
    public String getCliWhitelist() { return cliWhitelist; }
    public void setCliWhitelist(String cliWhitelist) { this.cliWhitelist = cliWhitelist != null ? cliWhitelist : ""; }
    public String getCliToolPrompt() { return cliToolPrompt; }
    public void setCliToolPrompt(String cliToolPrompt) { this.cliToolPrompt = cliToolPrompt != null ? cliToolPrompt : ""; }
    public String getWorkplaceDirectoryPath() { return workplaceDirectoryPath; }
    public void setWorkplaceDirectoryPath(String workplaceDirectoryPath) { this.workplaceDirectoryPath = workplaceDirectoryPath != null ? workplaceDirectoryPath : ""; }
    public String getCustomSystemPrompt() { return customSystemPrompt; }
    public void setCustomSystemPrompt(String customSystemPrompt) { this.customSystemPrompt = customSystemPrompt != null ? customSystemPrompt : ""; }

    public boolean isEnablePlanMode() { return enablePlanMode; }
    public void setEnablePlanMode(boolean enablePlanMode) { this.enablePlanMode = enablePlanMode; }

    @Override
    public String toString() {
        return "AgentConfig{" +
                "apiProvider=" + apiProvider +
                ", model='" + model + '\'' +
                ", enableSearch=" + enableSearch +
                ", enableMcp=" + enableMcp +
                ", enableRagMcp=" + enableRagMcp +
                ", enableChromeMcp=" + enableChromeMcp +
                ", enableFileSystemAccess=" + enableFileSystemAccess +
                ", enableSkills=" + enableSkills +
                '}';
    }
}
