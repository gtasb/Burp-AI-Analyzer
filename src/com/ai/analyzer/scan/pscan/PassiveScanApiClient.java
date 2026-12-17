package com.ai.analyzer.scan.pscan;

import burp.api.montoya.MontoyaApi;
import burp.api.montoya.http.message.HttpRequestResponse;
import com.ai.analyzer.core.AgentConfig.ApiProvider;
import com.ai.analyzer.project.ProjectContext;
import com.ai.analyzer.tools.CurlTools;
import com.ai.analyzer.tools.WebSearchTools;
import com.ai.analyzer.agent.mcpclient.CustomMcpConfig;
import com.ai.analyzer.agent.mcpclient.CustomMcpConfigParser;
import com.ai.analyzer.core.PluginSettings;
import com.ai.analyzer.util.AppLogBuffer;
import com.ai.analyzer.util.DebugContext;
import com.ai.analyzer.util.HttpFormatter;
import com.ai.analyzer.agent.runtime.ReActAgentRuntime;
import com.ai.analyzer.agent.runtime.RuntimeEvent;
import com.ai.analyzer.agent.runtime.RuntimeEventListener;
import com.ai.analyzer.core.AgentScopeModelFactory;
import com.ai.analyzer.agent.mcpclient.AgentScopeMcpManager;
import io.agentscope.core.tool.Toolkit;
import com.ai.analyzer.scan.rulesmatch.PreScanFilterManager;
import com.ai.analyzer.scan.rulesmatch.PreScanFilter;
import com.ai.analyzer.scan.rulesmatch.ScanMatch;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import lombok.Getter;

import java.io.File;
import java.io.FileInputStream;
import java.io.ObjectInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 被动扫描专用的AI API客户端 (AgentScope)
 *
 * 设计原则（DAST风格）：
 * 1. 完整功能 - 支持MCP工具调用、联网搜索等
 * 2. 松耦合 - 与主AgentApiClient分离，有独立的状态管理
 * 3. 线程安全 - 使用同步机制保护共享资源
 */
public class PassiveScanApiClient {

    // API配置
    @Getter
    private String apiKey;
    @Getter
    private String apiUrl;
    @Getter
    private String model;
    private String maxTokens = "";
    private String customParameters = "";
    /** 模型思考强度：""（默认/不发送）/ low / medium / high */
    private String thinkingEffort = "";
    @Getter
    private ApiProvider apiProvider = ApiProvider.DASHSCOPE;

    // Burp API引用
    private MontoyaApi api;

    // 前置扫描过滤器管理器
    private PreScanFilterManager preScanFilterManager;

    // 功能开关
    @Getter
    private boolean enableSearch = false;
    @Getter
    private String searchMode = "enableSearch";
    @Getter
    private String tavilyApiKey = "";
    @Getter
    private String tavilyBaseUrl = "";
    @Getter
    private String googleSearchApiKey = "";
    @Getter
    private String googleSearchCsi = "";
    @Getter
    private boolean enableMcp = false;
    private boolean enableBurpMcpSendTools = false;
    @Getter
    private String BurpMcpUrl = "http://127.0.0.1:9876/";
    @Getter
    private String burpMcpAuthorization = "";
    @Getter
    private boolean enableRagMcp = false;
    @Getter
    private String ragMcpUrl = "";
    @Getter
    private String ragMcpDocumentsPath = "";
    @Getter
    private boolean enableChromeMcp = false;
    @Getter
    private String chromeMcpUrl = "";
    @Getter
    private boolean enableFileSystemAccess = false;
    @Getter
    private boolean enableCliTool = false;
    /** 镜像自主动端的文件沙箱开关（ReActAgent 无 Harness 文件系统，此处不改变行为） */
    private boolean enableFileSystemSandbox = false;
    /** 被动扫描 ReAct 循环单轮上限，必须 > 0 */
    private int passiveMaxIters = 15;
    @Getter
    private String cliWhitelist = "";
    @Getter
    private String cliToolPrompt = "";
    @Getter
    private boolean enableSkills = false;
    @Getter
    private String skillsDirectoryPath = "";
    @Getter
    private String workplaceDirectoryPath = "";
    @Getter
    private String customSystemPrompt = "";

    // 自定义 MCP 服务器配置（JSON 字符串，简版数组格式）
    @Getter
    private String customMcpConfigJson = "";
    private List<CustomMcpConfig> customMcpConfigs = Collections.emptyList();

    /** 被动扫描默认模型并发预算（可后续接配置项）。模型调用是稀缺资源，用信号量而非线程数控制。 */
    private static final int DEFAULT_MODEL_CONCURRENCY = 3;

    // ========== AgentScope 运行时 ==========
    /**
     * 每个项目一个运行时：图谱工具、文件读取根、shell 工作目录都绑定在项目上。
     * 切换项目时旧项目的在途分析继续用自己的运行时，结果写回原项目。key 为项目 id（未绑定项目时为空串）。
     */
    private final java.util.Map<Object, ReActAgentRuntime> runtimes = new java.util.concurrent.ConcurrentHashMap<>();
    /** 未绑定项目时的键 */
    private static final Object NO_PROJECT = new Object();
    /** 未显式传项目时（旧调用方、预热）使用的项目来源。 */
    private volatile java.util.function.Supplier<ProjectContext> projectSupplier = () -> null;
    /** 串行化运行时构建：默认 3 个消费者线程会同时触发首次初始化 */
    private final Object agentScopeInitLock = new Object();
    /** 设置变更代数：构建期间发生的 invalidate 会让新 runtime 作废 */
    private final java.util.concurrent.atomic.AtomicLong runtimeGeneration = new java.util.concurrent.atomic.AtomicLong();
    /** 模型并发预算：同一时间最多允许的并流 LLM 调用数（模型是稀缺资源，不是线程） */
    private final java.util.concurrent.Semaphore modelSemaphore =
            new java.util.concurrent.Semaphore(DEFAULT_MODEL_CONCURRENCY);

    // 系统提示词缓存
    private volatile String cachedSystemPrompt;
    private volatile int cachedPromptConfigHash;

    /**
     * 无参构造函数，从配置文件加载设置
     */
    public PassiveScanApiClient() {
        loadSettingsFromFile();
    }

    /**
     * 带MontoyaApi的构造函数
     */
    public PassiveScanApiClient(MontoyaApi api) {
        this.api = api;
        loadSettingsFromFile();
    }

    /**
     * 无参构造函数
     */
    public PassiveScanApiClient(MontoyaApi api, String apiUrl, String apiKey) {
        this.api = api;
        if (apiUrl != null && !apiUrl.trim().isEmpty() && apiKey != null && !apiKey.trim().isEmpty()) {
            this.apiUrl = apiUrl.trim();
            this.apiKey = apiKey.trim();
        } else {
            loadSettingsFromFile();
        }
    }

    private void invalidateAgentScopeRuntime() {
        runtimeGeneration.incrementAndGet();
        for (Object key : List.copyOf(runtimes.keySet())) {
            ReActAgentRuntime old = runtimes.remove(key);
            if (old != null) {
                try { old.shutdown(); } catch (Exception ignored) {}
            }
        }
    }

    public void setProjectSupplier(java.util.function.Supplier<ProjectContext> supplier) {
        this.projectSupplier = supplier != null ? supplier : () -> null;
    }

    /** 释放某个项目的运行时（项目元数据变更后提示词需重建，或项目已删除）。 */
    public void releaseProject(ProjectContext ctx) {
        ReActAgentRuntime old = runtimes.remove(keyOf(ctx));
        if (old != null) {
            try { old.shutdown(); } catch (Exception ignored) {}
        }
        if (ctx != null) noteSubscribedProjects.remove(ctx);
    }

    /** 释放已关闭项目（删除/换工作区根）的运行时。 */
    public void releaseClosedProjects() {
        for (Object key : List.copyOf(runtimes.keySet())) {
            if (key instanceof ProjectContext ctx && ctx.isClosed()) releaseProject(ctx);
        }
    }

    private ProjectContext resolve(ProjectContext ctx) {
        return ctx != null ? ctx : projectSupplier.get();
    }

    /** 按项目实例：换工作区根后新旧两个默认项目 id 相同，但不能共用绑定了旧图谱的运行时。 */
    private static Object keyOf(ProjectContext ctx) {
        return ctx == null ? NO_PROJECT : ctx;
    }

    // ========== 配置 Setter ==========

    public void setApi(MontoyaApi api) { this.api = api; }

    public void setApiKey(String apiKey) {
        if (apiKey != null && !apiKey.equals(this.apiKey)) {
            this.apiKey = apiKey;
            invalidateAgentScopeRuntime();
        }
    }

    /**
     * 统一配置消费：与 {@code AgentApiClient.applySnapshot} 同源的一份
     * {@link com.ai.analyzer.core.AgentConnectionConfig} 映射到被动侧字段。
     * 替代历史手抄的 syncApiConfigToPassiveScan（30 行、多处易漂移）。
     */
    public void applySnapshot(com.ai.analyzer.core.AgentConnectionConfig snapshot) {
        if (snapshot == null) return;
        setApiUrl(snapshot.apiUrl());
        setApiKey(snapshot.apiKey());
        setModel(snapshot.model());
        setMaxTokens(snapshot.maxTokens());
        setThinkingEffort(snapshot.thinkingEffort());
        if (snapshot.apiProvider() != null) {
            setApiProvider(snapshot.apiProvider().getDisplayName());
        }
        setEnableSearch(snapshot.enableSearch());
        setSearchMode(snapshot.searchMode());
        setTavilyApiKey(snapshot.tavilyApiKey());
        setTavilyBaseUrl(snapshot.tavilyBaseUrl());
        setGoogleSearchApiKey(snapshot.googleSearchApiKey());
        setGoogleSearchCsi(snapshot.googleSearchCsi());
        setEnableMcp(snapshot.enableMcp());
        setEnableBurpMcpSendTools(snapshot.enableBurpMcpSendTools());
        setBurpMcpUrl(snapshot.burpMcpUrl());
        setBurpMcpAuthorization(snapshot.burpMcpAuthorization());
        setEnableRagMcp(snapshot.enableRagMcp());
        setRagMcpUrl(snapshot.ragMcpUrl());
        setRagMcpDocumentsPath(snapshot.ragMcpDocumentsPath());
        setEnableChromeMcp(snapshot.enableChromeMcp());
        setChromeMcpUrl(snapshot.chromeMcpUrl());
        setEnableFileSystemAccess(snapshot.enableFileSystemAccess());
        setCustomMcpConfigJson(snapshot.customMcpConfigJson());
        setEnableCliTool(snapshot.enableCliTool());
        setEnableFileSystemSandbox(snapshot.enableFileSystemSandbox());
        setCliWhitelist(snapshot.cliWhitelist());
        setCliToolPrompt(snapshot.cliToolPrompt());
        setEnableSkills(snapshot.enableSkills());
        setSkillsDirectoryPath(snapshot.skillsDirectoryPath());
        setCustomSystemPrompt(snapshot.customActiveSystemPrompt());
        setWorkplaceDirectoryPath(snapshot.workplaceDirectoryPath());
    }

    public void setApiUrl(String apiUrl) {
        if (apiUrl != null && !apiUrl.equals(this.apiUrl)) {
            this.apiUrl = apiUrl;
            invalidateAgentScopeRuntime();
        }
    }

    public void setModel(String model) {
        if (model != null && !model.equals(this.model)) {
            this.model = model;
            invalidateAgentScopeRuntime();
        }
    }

    public void setMaxTokens(String maxTokens) {
        if (maxTokens == null) maxTokens = "";
        String normalized = maxTokens.trim();
        if (!java.util.Objects.equals(this.maxTokens, normalized)) {
            this.maxTokens = normalized;
            invalidateAgentScopeRuntime();
        }
    }

    public void setCustomParameters(String customParameters) {
        String normalized = customParameters == null ? "" : customParameters;
        if (!java.util.Objects.equals(this.customParameters, normalized)) {
            this.customParameters = normalized;
            invalidateAgentScopeRuntime();
        }
    }

    public void setThinkingEffort(String thinkingEffort) {
        String normalized = thinkingEffort == null ? "" : thinkingEffort.trim().toLowerCase();
        if (!java.util.Objects.equals(this.thinkingEffort, normalized)) {
            this.thinkingEffort = normalized;
            invalidateAgentScopeRuntime();
        }
    }

    public void setApiProvider(ApiProvider apiProvider) {
        if (apiProvider != null && apiProvider != this.apiProvider) {
            this.apiProvider = apiProvider;
            invalidateAgentScopeRuntime();
        }
    }

    public void setApiProvider(String providerName) {
        setApiProvider(ApiProvider.fromDisplayName(providerName));
    }

    public void setEnableSearch(boolean v) {
        if (v != this.enableSearch) { this.enableSearch = v; invalidateAgentScopeRuntime(); }
    }

    public void setSearchMode(String v) {
        if (v == null) v = "enableSearch";
        if (!v.equals(this.searchMode)) { this.searchMode = v; invalidateAgentScopeRuntime(); }
    }

    public void setTavilyApiKey(String v) {
        if (v == null) v = "";
        if (!v.equals(this.tavilyApiKey)) { this.tavilyApiKey = v; invalidateAgentScopeRuntime(); }
    }

    public void setTavilyBaseUrl(String v) {
        if (v == null) v = "";
        if (!v.equals(this.tavilyBaseUrl)) { this.tavilyBaseUrl = v; invalidateAgentScopeRuntime(); }
    }

    public void setGoogleSearchApiKey(String v) {
        if (v == null) v = "";
        if (!v.equals(this.googleSearchApiKey)) { this.googleSearchApiKey = v; invalidateAgentScopeRuntime(); }
    }

    public void setGoogleSearchCsi(String v) {
        if (v == null) v = "";
        if (!v.equals(this.googleSearchCsi)) { this.googleSearchCsi = v; invalidateAgentScopeRuntime(); }
    }

    public void setEnableMcp(boolean v) {
        if (v != this.enableMcp) { this.enableMcp = v; invalidateAgentScopeRuntime(); }
    }

    public void setEnableBurpMcpSendTools(boolean v) {
        if (v != this.enableBurpMcpSendTools) { this.enableBurpMcpSendTools = v; invalidateAgentScopeRuntime(); }
    }

    public void setBurpMcpUrl(String v) {
        if (v == null || v.trim().isEmpty()) v = "http://127.0.0.1:9876/";
        if (!v.equals(this.BurpMcpUrl)) { this.BurpMcpUrl = v; invalidateAgentScopeRuntime(); }
    }

    public void setBurpMcpAuthorization(String v) {
        if (v == null) v = "";
        if (!v.equals(this.burpMcpAuthorization)) { this.burpMcpAuthorization = v; invalidateAgentScopeRuntime(); }
    }

    public void setEnableRagMcp(boolean v) {
        if (v != this.enableRagMcp) { this.enableRagMcp = v; invalidateAgentScopeRuntime(); }
    }

    public void setRagMcpUrl(String v) {
        if (v == null || v.trim().isEmpty()) v = "";
        if (!v.equals(this.ragMcpUrl)) { this.ragMcpUrl = v; invalidateAgentScopeRuntime(); }
    }

    public void setRagMcpDocumentsPath(String v) {
        if (v == null) v = "";
        if (!v.equals(this.ragMcpDocumentsPath)) { this.ragMcpDocumentsPath = v; invalidateAgentScopeRuntime(); }
    }

    public void setEnableChromeMcp(boolean v) {
        if (v != this.enableChromeMcp) { this.enableChromeMcp = v; invalidateAgentScopeRuntime(); }
    }

    public void setChromeMcpUrl(String v) {
        if (v == null || v.trim().isEmpty()) v = "";
        if (!v.equals(this.chromeMcpUrl)) { this.chromeMcpUrl = v; invalidateAgentScopeRuntime(); }
    }

    public void setEnableFileSystemAccess(boolean v) {
        if (v != this.enableFileSystemAccess) { this.enableFileSystemAccess = v; invalidateAgentScopeRuntime(); }
    }

    public void setEnableCliTool(boolean v) {
        if (v != this.enableCliTool) { this.enableCliTool = v; invalidateAgentScopeRuntime(); }
    }

    /**
     * 镜像主动端的文件沙箱开关。被动扫描走 ReActAgent（无 Harness 文件系统），
     * 该开关在此不产生行为差异，仅保持配置同步，避免设置面板保存后两端状态漂移。
     */
    public void setEnableFileSystemSandbox(boolean v) {
        this.enableFileSystemSandbox = v;
    }

    public boolean isEnableFileSystemSandbox() {
        return this.enableFileSystemSandbox;
    }

    /** 被动扫描 ReAct 循环单轮上限（>=1） */
    public int getPassiveMaxIters() {
        return this.passiveMaxIters;
    }

    public void setPassiveMaxIters(int v) {
        int clamped = Math.max(1, v);
        if (clamped != this.passiveMaxIters) {
            this.passiveMaxIters = clamped;
            invalidateAgentScopeRuntime();
        }
    }

    public void setCliWhitelist(String v) {
        if (v == null) v = "";
        if (!v.equals(this.cliWhitelist)) { this.cliWhitelist = v; invalidateAgentScopeRuntime(); }
    }

    public void setCliToolPrompt(String v) {
        if (v == null) v = "";
        if (!v.equals(this.cliToolPrompt)) { this.cliToolPrompt = v; invalidateAgentScopeRuntime(); }
    }

    public void setEnableSkills(boolean v) {
        if (v != this.enableSkills) { this.enableSkills = v; invalidateAgentScopeRuntime(); }
    }

    public void setSkillsDirectoryPath(String v) {
        if (v == null) v = "";
        if (!v.equals(this.skillsDirectoryPath)) { this.skillsDirectoryPath = v; invalidateAgentScopeRuntime(); }
    }

    public void setWorkplaceDirectoryPath(String workplaceDirectoryPath) {
        String normalized = workplaceDirectoryPath == null ? "" : workplaceDirectoryPath.trim();
        boolean changed = !java.util.Objects.equals(this.workplaceDirectoryPath, normalized);
        this.workplaceDirectoryPath = normalized;
        // RestrictedReadTool / ShellExecTool 在构建时捕获了旧路径，必须重建 runtime，
        // 否则 .cache 落盘内容会被旧的 allowedRoot 拒绝，Agent 只能看到预览。
        if (changed) {
            invalidateAgentScopeRuntime();
        }
    }

    /** 解析自定义 MCP JSON：任何异常都降级为空列表。该构造器在插件加载路径上，绝不能抛。 */
    private static List<com.ai.analyzer.agent.mcpclient.CustomMcpConfig> parseCustomMcpQuietly(String json) {
        try {
            return CustomMcpConfigParser.parse(json);
        } catch (Exception e) {
            return List.of();
        }
    }

    public void setCustomMcpConfigJson(String v) {
        String normalized = v == null ? "" : v;
        if (!normalized.equals(this.customMcpConfigJson)) {
            this.customMcpConfigJson = normalized;
            this.customMcpConfigs = parseCustomMcpQuietly(normalized);
            invalidateAgentScopeRuntime();
        }
    }

    public void setCustomSystemPrompt(String v) {
        String normalized = v == null ? "" : v;
        if (!java.util.Objects.equals(this.customSystemPrompt, normalized)) {
            this.customSystemPrompt = normalized;
            cachedSystemPrompt = null;
        }
    }

    public void setPreScanFilterManager(PreScanFilterManager preScanFilterManager) {
        this.preScanFilterManager = preScanFilterManager;
    }

    @Deprecated
    public void setPreScanFilterManager(PreScanFilterManager preScanFilterManager, boolean noop) {
        this.preScanFilterManager = preScanFilterManager;
    }

    // ========== AgentScope 运行时初始化 ==========

    private ReActAgentRuntime ensureAgentScopeInitialized(ProjectContext ctx) {
        Object key = keyOf(ctx);
        releaseClosedProjects();
        ReActAgentRuntime existing = runtimes.get(key);
        if (existing != null) return existing;
        synchronized (agentScopeInitLock) {
            existing = runtimes.get(key);
            if (existing != null) return existing;
            long generation = runtimeGeneration.get();
            ReActAgentRuntime built = buildRuntime(ctx);
            if (generation != runtimeGeneration.get() || (ctx != null && ctx.isClosed())) {
                // 构建期间设置被修改或项目已删除：丢弃按旧配置构建的实例
                try { built.shutdown(); } catch (Exception ignored) {}
                throw new IllegalStateException("配置已变更或项目已关闭，请重试");
            }
            runtimes.put(key, built);
            if (ctx != null && ctx.isClosed()) {
                // put 与项目关闭之间的窗口：不留绑定旧图谱的运行时
                releaseProject(ctx);
                throw new IllegalStateException("所属项目已关闭");
            }
            return built;
        }
    }

    /** 后台预热（被动侧）：提前建模型/Toolkit/MCP，并构建一次轻量 ReActAgent。 */
    public void warmup() {
        if (apiKey == null || apiKey.isBlank()) {
            return;
        }
        try {
            ensureAgentScopeInitialized(projectSupplier.get()).warmup();
        } catch (Exception e) {
            logDebug("被动侧预热失败: " + e.getMessage());
        }
    }

    private ReActAgentRuntime buildRuntime(ProjectContext ctx) {
        // 文件读取根与 shell 工作目录：项目目录（超长报文按项目落盘在 <项目>/.cache）
        String projectDir = ctx != null ? ctx.dataDir().toString() : workplaceDirectoryPath;
        try {
            // 1. 创建 AgentScope Model
            io.agentscope.core.model.Model asModel = AgentScopeModelFactory.create(
                    // 旧配置兼容：OpenAI兼容 + opencode.ai URL 归一化为 OpenCode Go（注入网关头）
                    ApiProvider.normalize(apiProvider, apiUrl),
                    apiKey,
                    apiUrl,
                    model,
                    isModelSearchEnabled(),
                    mergeMaxTokensIntoCustomParameters(customParameters, maxTokens),
                    thinkingEffort);
            logInfo("AgentScope Model 已创建: " + AgentScopeModelFactory.describeConfig(
                    apiProvider, apiUrl, model, isModelSearchEnabled()));

            // 2. 创建 Toolkit 并注册所有工具
            Toolkit asToolkit = new Toolkit();

            // 注：文件系统工具（read_file/write_file/edit_file/grep_files/glob_files/list_files）与 Shell 工具
            // （execute）由 Harness 原生提供（workspace 根约束、默认开启），
            // 开关通过 AgentScopeAgentRuntime.disableFilesystemTools()/disableShellTool() 映射；
            // 超长内容统一由原生 ToolResultEviction 落盘 + read_file 读回。

            // 注册 WebSearch 工具
            if (isTavilySearchEnabled()) {
                asToolkit.registerTool(WebSearchTools.tavily(tavilyApiKey, tavilyBaseUrl));
                logInfo("AgentScope WebSearchTools (Tavily) 已注册");
            } else if (isGoogleSearchEnabled()) {
                asToolkit.registerTool(WebSearchTools.google(googleSearchApiKey, googleSearchCsi));
                logInfo("AgentScope WebSearchTools (Google) 已注册");
            } else if (isDuckDuckGoSearchEnabled()) {
                asToolkit.registerTool(WebSearchTools.duckDuckGo());
                logInfo("AgentScope WebSearchTools (DuckDuckGo) 已注册");
            }

            // 注册浏览器渲染工具
            asToolkit.registerTool(new com.ai.analyzer.tools.BrowserRenderTool());

            // 受限 read_file：回读工作区 .cache/ 落盘的超长 HTTP 报文（ReActAgent 无 Harness 原生文件工具）
            asToolkit.registerTool(new com.ai.analyzer.tools.RestrictedReadTool(projectDir));
            logInfo("AgentScope RestrictedReadTool（受限 read_file）已注册");

            // 资产图谱（SQLite）：节点/边/证据 + 人类与 Agent 的笔记、节点评估
            if (ctx != null) {
                // 绑定到该项目的图谱：切换项目后在途分析仍写回原项目
                asToolkit.registerTool(new com.ai.analyzer.graph.GraphTool(ctx.graph(), "passive-agent"));
                ensureNoteBroadcastSubscribed(ctx);
                logInfo("AgentScope GraphTool（资产图谱 + 笔记）已注册: 项目 " + ctx.project().name());
            }

            // 注册 Burp 扩展工具（Intruder 发送 + 批量爆破）
            if (api != null) {
                asToolkit.registerTool(new CurlTools(api));
                logInfo("AgentScope CurlTools 已注册");
            }

            // 3. 注册 MCP 客户端
            if (hasAnyMcpEnabled()) {
                if (enableMcp && BurpMcpUrl != null && !BurpMcpUrl.trim().isEmpty()) {
                    // 发包工具黑名单：默认屏蔽经常 60s 超时的 http_send_request 系列
                    AgentScopeMcpManager.registerBurpMcp(asToolkit, BurpMcpUrl, burpMcpAuthorization, "passive-mcp",
                            enableBurpMcpSendTools ? java.util.Set.of() : AgentScopeMcpManager.BURP_SEND_TOOLS);
                }
                if (enableRagMcp) {
                    AgentScopeMcpManager.registerRagMcp(asToolkit, ragMcpUrl, "passive-mcp");
                }
                if (enableChromeMcp) {
                    AgentScopeMcpManager.registerChromeMcp(asToolkit, chromeMcpUrl, "passive-mcp");
                }
                for (var customConfig : customMcpConfigs) {
                    if (!customConfig.isEnabled() || !customConfig.isValid()) continue;
                    String transportType = customConfig.getRawType();
                    String url = customConfig.getUrl();
                    List<String> command = customConfig.getCommand();
                    String urlOrCommand = url != null && !url.isEmpty() ? url : (!command.isEmpty() ? command.get(0) : "");
                    List<String> args = command.size() > 1 ? command.subList(1, command.size()) : List.of();
                    java.util.Map<String, String> headers =
                            AgentScopeMcpManager.headersOf(customConfig);
                    AgentScopeMcpManager.registerCustomMcp(asToolkit,
                            customConfig.getName(),
                            transportType,
                            urlOrCommand,
                            args,
                            headers,
                            customConfig.getEnv(),
                            "passive-mcp");
                }
            }

            // 4. 构建系统提示词
            String systemPrompt = buildSystemPrompt() + projectPromptBlock(ctx);

            // 6. 创建每请求轻量 ReActAgent 运行时（被动扫描：无跨请求可变状态，隔离 + 信号量限并发）
            // CLI：ReActAgent 无内置 shell，启用时注册跨平台 ShellExecTool（内部按 OS 用 cmd.exe / sh）
            if (enableCliTool) {
                asToolkit.registerTool(new com.ai.analyzer.tools.ShellExecTool(projectDir));
            }
            // Skills：启用时注入技能仓库，ReActAgent 自动将 SKILL.md 提示注入上下文
            var runtimeBuilder = ReActAgentRuntime.builder()
                    .agentName("burp-passive-analyzer")
                    .model(asModel)
                    .systemPrompt(systemPrompt)
                    .toolkit(asToolkit)
                    .maxIters(Math.max(1, passiveMaxIters));
            if (enableSkills && skillsDirectoryPath != null && !skillsDirectoryPath.trim().isEmpty()) {
                try {
                    var skillRepository = new io.agentscope.core.skill.repository.FileSystemSkillRepository(
                            java.nio.file.Path.of(skillsDirectoryPath.trim()), false);
                    runtimeBuilder.skillRepositories(java.util.List.of(skillRepository));
                    logInfo("Skills 技能仓库已注入: " + skillsDirectoryPath);
                } catch (Exception e) {
                    logError("Skills 技能仓库注入失败: " + e.getMessage());
                }
            }
            ReActAgentRuntime built = runtimeBuilder.build();
            logInfo("ReActAgentRuntime 已创建（被动扫描，每请求隔离 + 信号量限并发）");
            return built;
        } catch (Exception e) {
            logError("AgentScope 运行时初始化失败: " + e.getMessage());
            throw new RuntimeException("AgentScope 运行时初始化失败", e);
        }
    }

    // ========== 功能开关查询 ==========

    public boolean isModelSearchEnabled() {
        return enableSearch && "enableSearch".equals(searchMode);
    }

    public boolean isTavilySearchEnabled() {
        return "tavily".equals(searchMode) && tavilyApiKey != null && !tavilyApiKey.isEmpty();
    }

    public boolean isGoogleSearchEnabled() {
        return "google".equals(searchMode) && googleSearchApiKey != null && !googleSearchApiKey.isEmpty();
    }

    public boolean isDuckDuckGoSearchEnabled() {
        return "duckduckgo".equals(searchMode);
    }

    public boolean hasAnyMcpEnabled() {
        return enableMcp || enableRagMcp || enableChromeMcp || !customMcpConfigs.isEmpty();
    }

    public boolean hasChromeMcpUrl() {
        return chromeMcpUrl != null && !chromeMcpUrl.trim().isEmpty();
    }

    public String getEffectiveRagDocumentsPath() {
        if (workplaceDirectoryPath != null && !workplaceDirectoryPath.trim().isEmpty()) {
            return new File(workplaceDirectoryPath.trim(), "rag").getAbsolutePath();
        }
        return ragMcpDocumentsPath != null ? ragMcpDocumentsPath.trim() : "";
    }
    public String getEffectiveBurpMcpUrl() { return BurpMcpUrl; }
    public String getEffectiveBurpMcpAuthorization() { return burpMcpAuthorization; }
    public List<CustomMcpConfig> getCustomMcpConfigs() { return customMcpConfigs; }

    // ========== 配置加载 ==========

    private void loadSettingsFromFile() {
        String defaultApiUrl = "https://dashscope.aliyuncs.com/api/v1";
        String defaultModel = "qwen3-max";

        File localSettingsFile = new File("ai_analyzer_settings.dat");
        if (localSettingsFile.exists()) {
            PluginSettings settings = loadSettingsFromFile(localSettingsFile);
            if (settings != null) {
                applySettings(settings, defaultApiUrl, defaultModel);
                return;
            }
        }

        File userSettingsFile = new File(System.getProperty("user.home"), ".burp_ai_analyzer_settings");
        if (userSettingsFile.exists()) {
            PluginSettings settings = loadSettingsFromFile(userSettingsFile);
            if (settings != null) {
                applySettings(settings, defaultApiUrl, defaultModel);
                return;
            }
        }

        this.apiUrl = defaultApiUrl;
        this.apiKey = "";
        this.model = defaultModel;
    }

    private void applySettings(PluginSettings settings, String defaultApiUrl, String defaultModel) {
        this.apiUrl = settings.getApiUrl() != null && !settings.getApiUrl().isEmpty()
            ? settings.getApiUrl() : defaultApiUrl;
        this.apiKey = settings.getApiKey() != null ? settings.getApiKey() : "";
        this.model = settings.getModel() != null && !settings.getModel().isEmpty()
            ? settings.getModel() : defaultModel;
        this.maxTokens = settings.getMaxTokens();
        this.customParameters = settings.getCustomParameters();
        this.thinkingEffort = settings.getThinkingEffort();
        this.apiProvider = ApiProvider.fromDisplayName(settings.getApiProvider());
        this.enableSearch = settings.isEnableSearch();
        this.searchMode = settings.getSearchMode();
        this.tavilyApiKey = settings.getTavilyApiKey();
        this.tavilyBaseUrl = settings.getTavilyBaseUrl();
        this.googleSearchApiKey = settings.getGoogleSearchApiKey();
        this.googleSearchCsi = settings.getGoogleSearchCsi();
        this.enableMcp = settings.isEnableMcp();
        this.enableBurpMcpSendTools = settings.isEnableBurpMcpSendTools();
        this.BurpMcpUrl = settings.getMcpUrl();
        this.burpMcpAuthorization = settings.getBurpMcpAuthorization();
        this.enableRagMcp = settings.isEnableRagMcp();
        this.ragMcpUrl = settings.getRagMcpUrl();
        this.ragMcpDocumentsPath = settings.getRagMcpDocumentsPath();
        this.enableChromeMcp = settings.isEnableChromeMcp();
        this.chromeMcpUrl = settings.getChromeMcpUrl();
        this.enableFileSystemAccess = settings.isEnableFileSystemAccess();
        this.enableCliTool = settings.isEnableCliTool();
        this.enableFileSystemSandbox = settings.isEnableFileSystemSandbox();
        this.passiveMaxIters = settings.getPassiveMaxIters();
        this.cliWhitelist = settings.getCliWhitelist();
        this.cliToolPrompt = settings.getCliToolPrompt();
        this.enableSkills = settings.isEnableSkills();
        this.skillsDirectoryPath = settings.getSkillsDirectoryPath();
        setWorkplaceDirectoryPath(settings.getWorkplaceDirectoryPath());
        this.customMcpConfigJson = settings.getCustomMcpConfigJson();
        this.customMcpConfigs = parseCustomMcpQuietly(this.customMcpConfigJson);
        this.customSystemPrompt = settings.getCustomPassiveSystemPrompt();
        com.ai.analyzer.util.TokenUsageTracker.instance().setBudget(settings.getTokenBudgetTokens());
    }

    /**
     * 被动侧没有独立的上下文预算，把 maxTokens 映射为模型的 max_tokens；
     * 若自定义参数里已经显式写了 max_tokens 则以自定义值为准。
     */
    private static String mergeMaxTokensIntoCustomParameters(String customParameters, String maxTokens) {
        int tokens;
        try {
            tokens = maxTokens == null || maxTokens.isBlank() ? 0 : Integer.parseInt(maxTokens.trim());
        } catch (NumberFormatException e) {
            tokens = 0;
        }
        String custom = customParameters == null ? "" : customParameters.trim();
        if (tokens <= 0) {
            return custom;
        }
        try {
            com.google.gson.JsonObject obj = custom.isEmpty()
                    ? new com.google.gson.JsonObject()
                    : com.google.gson.JsonParser.parseString(custom).getAsJsonObject();
            if (!obj.has("max_tokens") && !obj.has("maxTokens")) {
                obj.addProperty("max_tokens", tokens);
            }
            return obj.toString();
        } catch (Exception e) {
            // 自定义 JSON 非法时仍传递 max_tokens
            return "{\"max_tokens\":" + tokens + "}";
        }
    }

    private PluginSettings loadSettingsFromFile(File settingsFile) {
        try {
            return PluginSettings.loadCompat(settingsFile);
        } catch (Exception e) {
            return null;
        }
    }

    // ========== 主要分析方法 ==========

    /**
     * 被动扫描分析HTTP请求/响应
     */
    public String analyzeRequest(HttpRequestResponse requestResponse, AtomicBoolean cancelFlag) throws Exception {
        return analyzeRequest(requestResponse, cancelFlag, null);
    }

    public String analyzeRequest(HttpRequestResponse requestResponse, AtomicBoolean cancelFlag,
            Consumer<String> onChunk) throws Exception {
        return analyzeRequest(requestResponse, cancelFlag, onChunk, null);
    }

    /** @param project 任务所属项目（入队时捕获）；null 时取当前项目 */
    public String analyzeRequest(HttpRequestResponse requestResponse, AtomicBoolean cancelFlag,
            Consumer<String> onChunk, ProjectContext project) throws Exception {
        final ProjectContext ctx = resolve(project);
        // 先于任何落盘检查：已删除项目的排队请求不得重建 <项目>/.cache
        if (ctx != null && ctx.isClosed()) {
            throw new Exception("所属项目已删除，本次分析已放弃");
        }
        if (requestResponse == null) {
            return "## 风险等级: 无\n请求为空，无法分析。";
        }

        if (com.ai.analyzer.util.TokenUsageTracker.sharedOverBudget()) {
            logDebug("Token 预算已用尽，跳过本次分析");
            throw new Exception("Token 预算已用尽，本次分析未执行（不代表无风险）");
        }

        String url = "(unknown)";
        try {
            url = requestResponse.request().url();
            if (url != null && url.length() > 80) url = url.substring(0, 80) + "...";
        } catch (Exception ignored) {}

        logDebug("开始分析: " + url);

        // 格式化 + 清洗 HTTP 内容
        String httpContent = HttpFormatter.formatHttpRequestResponse(requestResponse);

        if (httpContent == null || httpContent.trim().isEmpty()) {
            logDebug("HTTP内容为空，跳过: " + url);
            throw new Exception("请求内容为空，无法分析");
        }

        HttpFormatter.PromptPrepareResult prepared =
                ctx != null ? HttpFormatter.prepareForPrompt(httpContent, "passive-http-content", ctx.cacheDir())
                        : HttpFormatter.prepareForPrompt(httpContent, "passive-http-content");
        if (prepared.cached) {
            logDebug("HTTP内容过长已缓存: " + prepared.originalLength + " 字符，提示词仅含预览与 fileId");
        }
        httpContent = prepared.promptText;

        String userContent = buildScanPrompt(httpContent, domainOf(requestResponse), originOf(requestResponse));

        // ========== 前置扫描器集成 ==========
        if (preScanFilterManager != null && preScanFilterManager.isEnabled()) {
            try {
                PreScanFilter filter = preScanFilterManager.getFilter();
                if (filter != null) {
                    List<ScanMatch> matches = filter.scan(requestResponse,
                        preScanFilterManager.getDefaultScanTimeout());
                    if (!matches.isEmpty()) {
                        String promptHint = PreScanFilter.buildPromptHint(matches);
                        userContent += promptHint;
                        logDebug("[PreScan] 检测到 " + matches.size() + " 个疑似漏洞特征");
                    }
                }
            } catch (Exception e) {
                logError("[PreScan] 扫描失败: " + e.getMessage());
            }
        }

        if (userContent == null || userContent.trim().isEmpty()) {
            throw new Exception("无法构建有效的分析请求");
        }

        userContent += RiskLevelParser.OUTPUT_CONTRACT;
        return doAgentScopeAnalysis(ctx, userContent, stableSessionId(ctx, domainOf(requestResponse)), cancelFlag, onChunk);
    }

    /**
     * 会话批次分析：将同一会话内的连续请求作为一次 LLM 调用，做序列级（流程/逻辑）分析。
     *
     * @param batchRequests 同一会话的连续请求（按时间先后，至少 2 个）
     */
    public String analyzeBatch(List<HttpRequestResponse> batchRequests, AtomicBoolean cancelFlag,
            Consumer<String> onChunk) throws Exception {
        return analyzeBatch(batchRequests, cancelFlag, onChunk, null);
    }

    public String analyzeBatch(List<HttpRequestResponse> batchRequests, AtomicBoolean cancelFlag,
            Consumer<String> onChunk, ProjectContext project) throws Exception {
        final ProjectContext ctx = resolve(project);
        if (ctx != null && ctx.isClosed()) {
            throw new Exception("所属项目已删除，本批次已放弃");
        }
        if (batchRequests == null || batchRequests.size() < 2) {
            if (batchRequests != null && batchRequests.size() == 1) {
                return analyzeRequest(batchRequests.get(0), cancelFlag, onChunk, ctx);
            }
            return "## 风险等级: 无\n批次为空，无法分析。";
        }

        // 预算闸门与单请求路径一致：批次是第 4 个消费点，跳过它会在预算耗尽后继续烧 token
        if (com.ai.analyzer.util.TokenUsageTracker.sharedOverBudget()) {
            throw new Exception("Token 预算已用尽，本批次未分析（不代表无风险）。请重置统计或提高预算");
        }

        logDebug("开始会话批次分析: " + batchRequests.size() + " 个连续请求, 会话="
                + RequestFingerprint.sessionKey(batchRequests.get(0)));

        String domain = domainOf(batchRequests.get(0));
        String userContent = buildBatchScanPrompt(batchRequests, domain, originOf(batchRequests.get(0)));
        return doAgentScopeAnalysis(ctx, userContent + RiskLevelParser.OUTPUT_CONTRACT,
                stableSessionId(ctx, domain), cancelFlag, onChunk);
    }

    /**
     * 每请求轻量 ReActAgent 流式分析公共骨架：信号量限并发 + 发送 userContent，收集流式响应。
     */
    private String doAgentScopeAnalysis(ProjectContext ctx, String userContent, String sessionId,
            AtomicBoolean cancelFlag, Consumer<String> onChunk) throws Exception {
        if (ctx != null && ctx.isClosed()) {
            throw new Exception("所属项目已删除，本次分析已放弃");
        }
        ReActAgentRuntime runtime = ensureAgentScopeInitialized(ctx);

        // 模型并发预算：拿不到许可且被取消时直接退出，不发起 LLM 调用
        boolean acquired = acquireModelPermit(cancelFlag);
        if (!acquired) {
            return "## 风险等级: 无\n分析已取消。";
        }

        StringBuilder resultBuilder = new StringBuilder();
        // 重试检查点：每次模型调用开始记录结果长度，RETRYING 时回滚失败尝试的半截文本
        final int[] attemptStart = {0};
        CompletableFuture<String> futureResult = new CompletableFuture<>();
        try {
            logDebug("使用 ReActAgent 发送流式请求（session=" + sessionId + "）");

            // chat() 内部同步 blockLast；放到独立线程执行，当前线程轮询取消信号，
            // 这样「停止扫描」能真正取消订阅（中断 LLM/工具），而不是等整轮跑完。
            Thread agentThread = new Thread(() -> {
                try {
                    runtime.chat(
                            userContent,
                            sessionId,
                            new RuntimeEventListener() {
                        @Override
                        public void onEvent(RuntimeEvent event) {
                            if (cancelFlag != null && cancelFlag.get()) return;
                            switch (event.type()) {
                                case MODEL_START -> {
                                    attemptStart[0] = resultBuilder.length();
                                }
                                case RETRYING -> {
                                    if (attemptStart[0] >= 0 && attemptStart[0] <= resultBuilder.length()) {
                                        resultBuilder.setLength(attemptStart[0]);
                                    }
                                    attemptStart[0] = resultBuilder.length();
                                    logDebug("流式请求中断，运行时自动重试: " + event.text());
                                }
                                case TEXT_DELTA -> {
                                    String text = event.text();
                                    if (text != null && !text.isEmpty()) {
                                        resultBuilder.append(text);
                                        if (onChunk != null) {
                                            onChunk.accept(text);
                                        }
                                    }
                                }
                                case TOOL_START -> {
                                    String toolName = event.toolName();
                                    if (toolName != null && !toolName.isEmpty()) {
                                        AppLogBuffer.tool("PassiveScanApiClient", toolName);
                                        // 工具可视化不再往文本流塞 [TOOL_BLOCK] 标记（旧「模型行为
                                        // 可视化」残留：流式纯文本期无法解析，收尾重渲染成乱码，
                                        // 还污染被动扫描结果与风险评级文本）
                                    }
                                }
                                case TOOL_END -> {
                                    String toolName = event.toolName();
                                    boolean toolFailed = event.toolFailed();
                                    AppLogBuffer.tool("PassiveScanApiClient", "executed: " + (toolName != null ? toolName : "unknown")
                                            + (toolFailed ? " (failed)" : " (ok)"));
                                    if (toolFailed && onChunk != null) {
                                        onChunk.accept("\n⚠️ 工具执行失败: " + escapeHtml(toolName != null ? toolName : "unknown") + "\n");
                                    }
                                }
                                case REPLY_END -> {
                                    logDebug("ReActAgent 流式输出完成");
                                    futureResult.complete(resultBuilder.toString());
                                }
                                case INTERRUPTED -> {
                                    // 被动扫描不存在人类插话入口；收到即视为正常收尾
                                    futureResult.complete(resultBuilder.toString());
                                }
                                case USAGE -> {
                                    com.ai.analyzer.util.TokenUsageTracker.instance().record(
                                            event.inputTokens(), event.outputTokens(),
                                            event.cachedTokens(), event.totalTokens());
                                }
                                case ERROR -> {
                                    Throwable err = event.error();
                                    futureResult.completeExceptionally(err != null ? err : new Exception("AgentScope unknown error"));
                                }
                                case THINKING -> {
                                    // 被动扫描场景下 THINKING 无 UI 展示，仅用于日志
                                }
                                default -> {
                                    // SUBAGENT, MEMORY — 静默处理
                                }
                            }
                        }

                        @Override
                        public void onComplete() {
                            if (!futureResult.isDone()) {
                                futureResult.complete(resultBuilder.toString());
                            }
                        }

                        @Override
                        public void onError(Throwable error) {
                            futureResult.completeExceptionally(error);
                        }
                    });
                } catch (Throwable t) {
                    futureResult.completeExceptionally(t);
                }
            }, "pscan-agent-" + sessionId);
            agentThread.setDaemon(true);
            agentThread.start();

            // 等待期间轮询取消信号：真正取消订阅，而不是只让消费线程丢弃事件
            while (agentThread.isAlive()) {
                if (cancelFlag != null && cancelFlag.get()) {
                    runtime.cancelAll();
                }
                try {
                    agentThread.join(200);
                } catch (InterruptedException ie) {
                    runtime.cancelAll();
                    Thread.currentThread().interrupt();
                    throw ie;
                }
            }
            if (!futureResult.isDone() && cancelFlag != null && cancelFlag.get()) {
                futureResult.complete(resultBuilder + "\n分析已取消。");
            }

            // 等待结果
            String result = futureResult.get(10, TimeUnit.MINUTES);
            logDebug("ReActAgent 分析完成，响应长度: " + (result != null ? result.length() : 0) + " 字符");
            if (result == null || result.isBlank()) {
                // 空回复不是"无风险"：记为错误，用户能看到并重试
                throw new Exception("模型没有返回分析内容（可能被截断或过滤）");
            }
            return result;
        } finally {
            if (acquired) {
                modelSemaphore.release();
            }
        }
    }

    /**
     * 获取模型并发许可（信号量），带超时轮询并响应取消信号。
     *
     * @return true 已拿到许可；false 表示等待期间被取消
     */
    /**
     * 取消所有在途的被动分析（停止扫描时调用）。ReActAgentRuntime 内部按订阅取消，
     * 会真正中断 LLM 调用与工具执行。
     */
    public void cancelInFlight() {
        for (ReActAgentRuntime runtime : runtimes.values()) {
            runtime.cancelAll();
        }
    }

    private boolean acquireModelPermit(AtomicBoolean cancelFlag) throws InterruptedException {
        while (true) {
            if (cancelFlag != null && cancelFlag.get()) {
                return false;
            }
            if (modelSemaphore.tryAcquire(1, TimeUnit.SECONDS)) {
                return true;
            }
        }
    }

    /** 取请求所属域名（用于稳定 sessionId）。 */
    private static String domainOf(HttpRequestResponse requestResponse) {
        String host = RequestFingerprint.hostOf(requestResponse);
        return (host == null || host.isEmpty()) ? "unknown" : host;
    }

    /** 与 GraphStore.rootOf 一致：scheme://host:port，作为图谱 root_id 传给 Agent。 */
    private static String originOf(HttpRequestResponse requestResponse) {
        try {
            var svc = requestResponse.request() != null ? requestResponse.request().httpService() : null;
            if (svc != null && svc.host() != null && !svc.host().isEmpty()) {
                // 与 GraphStore.rootOf 一致：host 小写，避免混合大小写 Host 拆成两个 root
                return (svc.secure() ? "https" : "http") + "://"
                        + svc.host().toLowerCase(java.util.Locale.ROOT) + ":" + svc.port();
            }
            String url = requestResponse.request() == null ? null : requestResponse.request().url();
            return url == null ? "" : com.ai.analyzer.graph.GraphNormalizers.parse("GET", url, null).origin();
        } catch (Exception e) {
            return "";
        }
    }

    /** 被动扫描稳定 sessionId：按域名稳定，避免每次分析都换 session 导致记忆/状态无法复用。 */
    private static String stableSessionId(ProjectContext ctx, String domain) {
        String d = domain == null || domain.isEmpty() ? "unknown" : domain;
        // 带上项目：同一站点在不同项目里的会话状态互不可见
        String p = ctx == null || ctx.isDefault() ? "" : ctx.id() + "-";
        return "pscan-" + p + d.replaceAll("[^a-zA-Z0-9._-]", "_");
    }

    /** 项目说明与目标范围；被动分析只在范围内的站点上主动测试。 */
    static String projectPromptBlock(ProjectContext ctx) {
        if (ctx == null) return "";
        var p = ctx.project();
        StringBuilder sb = new StringBuilder("\n# 当前项目\n项目名称: ").append(p.name()).append('\n');
        if (!p.description().isEmpty()) sb.append("项目说明: ").append(p.description()).append('\n');
        if (!p.scope().isEmpty()) {
            sb.append("目标范围: ").append(String.join(", ", p.scope()))
                    .append("（范围之外的主机禁止主动发送请求）\n");
        }
        return sb.toString();
    }

    public void clearContext() {
        invalidateAgentScopeRuntime();
        logInfo("共享聊天上下文已清空");
    }

    /**
     * 订阅图谱笔记的广播通知（只提醒，不承载数据）。
     * 其他 agent（含主动分析 agent 与人类）写入笔记后记录一条日志，
     * 正文由 agent 自行 graph_get_notes 拉取。
     */
    private final java.util.Set<ProjectContext> noteSubscribedProjects = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private void ensureNoteBroadcastSubscribed(ProjectContext ctx) {
        if (!noteSubscribedProjects.add(ctx)) return;
        try {
            String name = ctx.project().name();
            ctx.graph().subscribeNotes(note ->
                    logInfo("图谱笔记更新[" + name + "]: root=" + note.rootId()
                            + " v" + com.ai.analyzer.graph.GraphDatabase.noteVersion(note)
                            + " author=" + note.prop("author")));
        } catch (Exception e) {
            logDebug("图谱笔记广播订阅失败: " + e.getMessage());
        }
    }

    /**
     * 构建被动扫描的系统提示词，委托给 {@link SystemPromptBuilder}
     */
    private String buildSystemPrompt() {
        int hash = java.util.Objects.hash(
                enableSearch, enableMcp, enableRagMcp, enableChromeMcp,
                enableFileSystemAccess, enableSkills, ragMcpDocumentsPath,
                enableCliTool, enableBurpMcpSendTools,
                customSystemPrompt);
        String cached = cachedSystemPrompt;
        if (cached != null && hash == cachedPromptConfigHash) return cached;

        cached = new SystemPromptBuilder()
                .enableSearch(enableSearch)
                .enableMcp(enableMcp)
                .enableSkills(enableSkills)
                .cliToolEnabled(enableCliTool)
                .mcpSendToolsEnabled(enableBurpMcpSendTools)
                .customBasePrompt(customSystemPrompt)
                .build();
        cachedSystemPrompt = cached;
        cachedPromptConfigHash = hash;
        return cached;
    }

    /**
     * 构建扫描提示词（单个请求），并注入目标域名与图谱协作要求。
     */
    private String buildScanPrompt(String httpContent, String domain, String origin) {
        String d = domain == null || domain.isEmpty() ? "unknown" : domain;
        String root = origin == null || origin.isEmpty() ? d : origin;
        StringBuilder prompt = new StringBuilder();
        prompt.append("目标域名: ").append(d).append("（Origin: ").append(root).append("）\n\n");
        prompt.append("**协作要求（资产图谱）**：\n");
        prompt.append("- 分析前先调用 graph_overview(root_id=\"").append(root)
                .append("\") 和 graph_get_notes(root_id=\"").append(root)
                .append("\", since_version=0)，读取已知发现与人类留下的牵引\n");
        prompt.append("- 发现新接口/参数/指纹/能力特征时写入图谱：graph_upsert_observation / graph_upsert_fingerprint / graph_add_feature\n");
        prompt.append("- 有价值的结论、漏洞线索或下一步建议用 graph_add_note 写入，供其他 Agent 与人类复用\n");
        prompt.append("- 分析完一个接口后用 graph_assess_node 标记是否值得继续\n");
        prompt.append("- 人类写入的 instruction 类笔记是明确指令，优先执行\n\n");
        prompt.append("请分析以下HTTP请求/响应中的安全风险：\n\n");
        prompt.append("**特别注意**：\n");
        prompt.append("- 如果URL参数中包含URL（如 `src=http://...`、`url=https://...`、`redirect=...`），这是潜在的SSRF漏洞，**必须主动测试验证**\n");
        prompt.append("- 不要只报告可能存在，必须实际发送测试请求验证\n");
        prompt.append("- 如果发现可测试的高危漏洞，使用工具主动测试\n\n");
        prompt.append(httpContent);
        return prompt.toString();
    }

    /**
     * 构建会话批次分析提示词：强调流程/逻辑漏洞的序列级分析。
     * 批次内容过长时优先保留最新的请求（逻辑异常通常出现在序列尾部）。
     */
    private String buildBatchScanPrompt(List<HttpRequestResponse> batchRequests, String domain, String origin) {
        final int maxTotalLength = 30000;

        StringBuilder body = new StringBuilder();
        List<String> parts = new java.util.ArrayList<>();
        for (int i = 0; i < batchRequests.size(); i++) {
            HttpRequestResponse rr = batchRequests.get(i);
            String label = "#" + (i + 1) + " ";
            try {
                String url = rr.request().url();
                if (url != null) label += url;
            } catch (Exception ignored) {
            }

            String content = HttpFormatter.formatHttpRequestResponse(rr);
            if (content == null || content.isEmpty()) continue;
            HttpFormatter.PromptPrepareResult prepared =
                    HttpFormatter.prepareForPrompt(content, "passive-batch-content");
            parts.add("--- 请求 " + label + " ---\n" + prepared.promptText);
        }
        if (parts.isEmpty()) return null;

        // 从尾部向前保留，直到不超过总长度上限
        for (int i = parts.size() - 1; i >= 0; i--) {
            if (body.length() + parts.get(i).length() + 2 <= maxTotalLength) {
                body.insert(0, parts.get(i) + "\n\n");
            } else if (body.isEmpty()) {
                body.insert(0, parts.get(i));
                break;
            }
        }

        StringBuilder prompt = new StringBuilder();
        String d = domain == null || domain.isEmpty() ? "unknown" : domain;
        String root = origin == null || origin.isEmpty() ? d : origin;
        prompt.append("目标域名: ").append(d).append("（Origin: ").append(root).append("）\n");
        prompt.append("**协作要求（资产图谱）**：分析前先 graph_overview 与 graph_get_notes(root_id=\"")
                .append(root).append("\", since_version=0)；发现的新接口/特征/结论写入图谱；")
                .append("人类写入的 instruction 类笔记是明确指令，优先执行。\n\n");
        prompt.append("请分析以下**连续用户操作流量序列**（同一会话内按时间先后排列）中的安全风险。\n\n");
        prompt.append("**核心关注（逻辑漏洞，本序列分析的重点）**：\n");
        prompt.append("- 业务流程：识别完整操作流程，发现流程跳跃、状态机绕过、验证码/确认步骤被跳过\n");
        prompt.append("- 访问控制：同一操作在不同参数/不同身份下的响应差异（越权/IDOR）\n");
        prompt.append("- 状态依赖：后续请求是否依赖前置请求的状态（如未登录直接访问受保护操作、未创建先修改）\n");
        prompt.append("- 参数变化：序列中参数值跳变（订单号、用户ID、金额枚举）\n");
        prompt.append("- 常规漏洞同样分析（注入、XSS、CSRF 等）\n\n");
        prompt.append("**输出要求**：\n");
        prompt.append("- 每个请求单独标注是否存在风险（对应请求编号 #N）\n");
        prompt.append("- 逻辑漏洞请说明完整的触发流程（序列中哪些请求的组合导致漏洞）\n");
        prompt.append("- 如果整个序列无中等以上风险，只输出 \"风险等级: 无\"\n\n");
        prompt.append(body);
        return prompt.toString();
    }

    // ========== 日志方法 ==========

    private void logInfo(String message) {
        AppLogBuffer.info("PassiveScanApiClient", message);
        if (api != null) {
            api.logging().logToOutput("[PassiveScanApiClient] " + message);
        }
    }

    private void logError(String message) {
        AppLogBuffer.error("PassiveScanApiClient", message);
        if (api != null) {
            api.logging().logToError("[PassiveScanApiClient] " + message);
        }
    }

    private void logDebug(String message) {
        AppLogBuffer.debug("PassiveScanApiClient", message);
        if (api != null) {
            api.logging().logToOutput("[PassiveScan-DEBUG] " + message);
        }
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

}