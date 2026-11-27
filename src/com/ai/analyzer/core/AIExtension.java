package com.ai.analyzer;

import burp.api.montoya.BurpExtension;
import burp.api.montoya.MontoyaApi;
import com.ai.analyzer.ui.AIAnalyzerTab;
import com.ai.analyzer.core.AIContextMenuProvider;
import com.ai.analyzer.core.AISidePanelProvider;
import com.ai.analyzer.scan.rulesmatch.PreScanFilterManager;

public class AIExtension implements BurpExtension {
    @Override
    public void initialize(MontoyaApi api) {
        // 设置插件名称
        api.extension().setName("Ai Analyzer");

        // 初始化前置扫描过滤器管理器
        PreScanFilterManager preScanFilterManager = new PreScanFilterManager(api);
        boolean filterInitialized = preScanFilterManager.initialize();
        if (filterInitialized) {
            api.logging().logToOutput("[AIExtension] 前置扫描过滤器初始化成功");
        } else {
            api.logging().logToError("[AIExtension] 前置扫描过滤器初始化失败，该功能将不可用");
        }

        // 创建AI分析标签页（传递前置扫描管理器）
        AIAnalyzerTab analyzerTab = new AIAnalyzerTab(api, preScanFilterManager);
        api.userInterface().registerSuiteTab("Ai Analyzer", analyzerTab.getUiComponent());

        bindToBurpProject(api, analyzerTab);

        // 注册右键菜单
        AIContextMenuProvider contextMenuProvider = new AIContextMenuProvider(api, analyzerTab);
        api.userInterface().registerContextMenuItemsProvider(contextMenuProvider);

        // 注册AI Side Panel
        AISidePanelProvider sidePanelProvider = new AISidePanelProvider(api);
        // 将analyzerTab引用传递给sidePanelProvider，使其能够获取API配置
        sidePanelProvider.setAnalyzerTab(analyzerTab);
        
        api.userInterface().registerHttpRequestEditorProvider(sidePanelProvider);
        api.userInterface().registerHttpResponseEditorProvider(sidePanelProvider);

        // 注册卸载清理：停止分析、释放运行时，最后关闭各项目（SQLite 连接与 WAL 文件句柄）
        api.extension().registerUnloadingHandler(() -> {
            try {
                analyzerTab.disposeForUnload();
            } catch (Exception ignored) {
            }
            try {
                com.ai.analyzer.agent.mcpclient.AgentScopeMcpManager.closeAllSharedClients();
            } catch (Exception ignored) {
            }
        });

        // 输出日志到 Burp 的 Output 标签页
        api.logging().logToOutput("AI漏洞分析助手插件已成功加载！");
        api.logging().logToOutput("使用方法：");
        api.logging().logToOutput("1. 在AI分析标签页配置通义千问API Key");
        api.logging().logToOutput("2. 在任意HTTP请求上右键选择'发送到AI分析'");
        api.logging().logToOutput("3. 填写分析提示词，点击'开始分析'按钮");
        api.logging().logToOutput("4. 在Proxy和Repeater中使用AI Side Panel进行实时对话");
        api.logging().logToOutput("5. 启用被动扫描功能自动从HTTP History获取流量进行AI安全分析");
        api.logging().logToOutput("6. 启用前置扫描器快速匹配35+种已知漏洞特征（基于规则库）");
    }

    private static final String PROJECT_KEY = "ai-analyzer.projectId";

    /**
     * 与 Burp 项目文件绑定：打开哪个 .burp 就回到对应的 AI 项目。
     * 没绑定过的落盘 Burp 项目回到默认项目，避免沿用上一个目标的项目而把数据混进去；
     * 临时项目沿用上次使用的项目。
     */
    private static void bindToBurpProject(MontoyaApi api, AIAnalyzerTab tab) {
        try {
            var data = api.persistence().extensionData();
            var pm = tab.getProjectManager();
            String bound = data.getString(PROJECT_KEY);
            if (bound != null && pm.get(bound) != null) {
                tab.switchProject(bound);
            } else if (!"Temporary Project".equals(api.project().name())) {
                tab.switchProject(com.ai.analyzer.project.Project.DEFAULT_ID);
            }
            pm.addListener(change -> {
                if (change == com.ai.analyzer.project.ProjectManager.Change.SWITCHED) {
                    try {
                        data.setString(PROJECT_KEY, pm.current().id());
                    } catch (Exception ignored) {
                        // 社区版/临时项目可能不支持持久化，忽略
                    }
                }
            });
        } catch (Exception e) {
            api.logging().logToError("[AIExtension] 绑定 Burp 项目失败: " + e.getMessage());
        }
    }
}
