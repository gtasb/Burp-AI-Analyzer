package com.ai.analyzer.graph;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("GraphStore - 删除当前站点图谱")
class GraphDeleteRootTest {

    private GraphStore store;

    @BeforeEach
    void setUp() throws Exception {
        store = new GraphStore(Files.createTempDirectory("graph-delete-root-test"));
    }

    @AfterEach
    void tearDown() {
        store.close();
    }

    @Test
    @DisplayName("deleteRoot 只删除该站点的节点/边/笔记，其它站点与原数据不受影响")
    void deleteRootRemovesOnlySelectedSite() {
        store.upsertAgentObservation("INTERFACE", "GET /a", "https://a.example", "probe", "1");
        store.upsertAgentObservation("INTERFACE", "GET /b", "https://b.example", "probe", "1");
        List<String> roots = store.listRoots();
        assertThat(roots).hasSize(2);
        String rootA = roots.stream().filter(r -> r.contains("a.example")).findFirst().orElseThrow();
        String rootB = roots.stream().filter(r -> r.contains("b.example")).findFirst().orElseThrow();
        store.addNote(rootA, null, "A 站点笔记", "note", "human", "human");
        store.addNote(rootB, null, "B 站点笔记", "note", "human", "human");
        assertThat(store.listNodes(rootA, 500)).isNotEmpty();
        assertThat(store.listEdges(rootA, 500)).isNotEmpty();
        assertThat(store.listNotes(rootA, 0)).hasSize(1);

        int deleted = store.deleteRoot(rootA);

        assertThat(deleted).isGreaterThan(0);
        assertThat(store.listRoots()).containsExactly(rootB);
        assertThat(store.listNodes(rootA, 500)).isEmpty();
        assertThat(store.listEdges(rootA, 500)).isEmpty();
        assertThat(store.listNotes(rootA, 0)).isEmpty();
        assertThat(store.listNodes(rootB, 500)).isNotEmpty();
        assertThat(store.listEdges(rootB, 500)).isNotEmpty();
        assertThat(store.listNotes(rootB, 0)).hasSize(1);
    }

    @Test
    @DisplayName("删除裸 host / 未知站点安全返回 0")
    void deleteByHostAndUnknownRoot() {
        store.upsertAgentObservation("INTERFACE", "GET /a", "https://a.example", "probe", "1");
        String rootA = store.listRoots().get(0);

        assertThat(store.deleteRoot("unknown.invalid")).isZero();
        assertThat(store.deleteRoot(null)).isZero();
        assertThat(store.deleteRoot("  ")).isZero();
        assertThat(store.listRoots()).containsExactly(rootA);

        assertThat(store.deleteRoot("a.example")).as("裸 host 也能命中已建档站点").isGreaterThan(0);
        assertThat(store.listRoots()).isEmpty();
    }
}
