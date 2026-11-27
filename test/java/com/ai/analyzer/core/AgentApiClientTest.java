package com.ai.analyzer.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("AgentApiClient - 基础行为")
class AgentApiClientTest {

    @Test
    @DisplayName("active agent no longer writes fact anchors; organizer tool does")
    void activeAnalysisLeavesFactAnchorToOrganizer(@TempDir Path tempDir) throws Exception {
        com.ai.analyzer.graph.GraphStore store = new com.ai.analyzer.graph.GraphStore(tempDir);
        try {
            burp.api.montoya.http.message.HttpRequestResponse rr =
                    org.mockito.Mockito.mock(burp.api.montoya.http.message.HttpRequestResponse.class);
            burp.api.montoya.http.message.requests.HttpRequest req =
                    org.mockito.Mockito.mock(burp.api.montoya.http.message.requests.HttpRequest.class);
            org.mockito.Mockito.when(rr.request()).thenReturn(req);
            org.mockito.Mockito.when(req.method()).thenReturn("GET");
            org.mockito.Mockito.when(req.url()).thenReturn("https://fact.example/api/x");
            org.mockito.Mockito.when(req.bodyToString()).thenReturn("");
            store.observe(rr);

            AgentApiClient client = new AgentApiClient("http://localhost", "k");
            assertThat(client.getRole()).isEqualTo(AgentRole.ACTIVE);

            String root = "https://fact.example:443";
            assertThat(store.listNodes(root, 100))
                    .noneMatch(n -> n.type() == com.ai.analyzer.graph.GraphTypes.NodeType.ANALYSIS_FACT);

            // 整理 agent 通过图谱工具落事实锚点
            new com.ai.analyzer.graph.GraphTool(store, "organizer")
                    .recordAnalysisFact("GET", "https://fact.example/api/x", "organizer summary");

            assertThat(store.listNodes(root, 100))
                    .anyMatch(n -> n.type() == com.ai.analyzer.graph.GraphTypes.NodeType.ANALYSIS_FACT);
            assertThat(store.listEdges(root, 100))
                    .anyMatch(e -> e.relationType() == com.ai.analyzer.graph.GraphTypes.EdgeType.COVERS);
        } finally {
            store.close();
        }
    }

    @Test
    @DisplayName("role-specific clients have distinct agent names")
    void roleSpecificAgentNames() {
        burp.api.montoya.MontoyaApi api = org.mockito.Mockito.mock(burp.api.montoya.MontoyaApi.class);
        AgentApiClient active = new AgentApiClient(api, "http://localhost", "k", AgentRole.ACTIVE);
        AgentApiClient sidebar = new AgentApiClient(api, "http://localhost", "k", AgentRole.SIDEBAR);
        AgentApiClient organizer = new AgentApiClient(api, "http://localhost", "k", AgentRole.ORGANIZER);

        assertThat(active.getAgentName()).isEqualTo("burp-ai-active");
        assertThat(sidebar.getAgentName()).isEqualTo("burp-ai-sidebar");
        assertThat(organizer.getAgentName()).isEqualTo("burp-ai-organizer");
        assertThat(active.getRole()).isNotEqualTo(sidebar.getRole());
    }

    @Test
    @DisplayName("normalizePath (8.3 短路径转换) 已删除：它会损坏中文路径且在 EDT 起 cmd")
    void normalizePathRemoved() {
        assertThat(java.util.Arrays.stream(AgentApiClient.class.getDeclaredMethods())
                .map(java.lang.reflect.Method::getName))
                .doesNotContain("normalizePath");
    }

    @Test
    @DisplayName("workplace 路径（含空格/中文）原样保存，不再改写")
    void workplacePathKeptVerbatim(@TempDir Path tempDir) {
        String dir = tempDir.resolve("我的 项目").toString();
        AgentApiClient client = new AgentApiClient("http://localhost", "k");
        client.setWorkplaceDirectoryPath(dir);
        assertThat(client.getConfig().getWorkplaceDirectoryPath()).isEqualTo(dir);
        assertThat(new File(dir)).as("不应再为短路径转换而创建目录").doesNotExist();
    }
}
