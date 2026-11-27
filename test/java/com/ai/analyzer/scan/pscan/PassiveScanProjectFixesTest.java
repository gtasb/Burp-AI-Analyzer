package com.ai.analyzer.scan.pscan;

import burp.api.montoya.MontoyaApi;
import burp.api.montoya.http.Http;
import burp.api.montoya.http.HttpService;
import burp.api.montoya.http.message.HttpRequestResponse;
import burp.api.montoya.http.message.requests.HttpRequest;
import burp.api.montoya.logging.Logging;
import com.ai.analyzer.project.ProjectContext;
import com.ai.analyzer.project.ProjectManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 被动扫描按项目隔离的回归：排查报告里确认过的缺陷。 */
@DisplayName("被动扫描 - 项目隔离回归")
class PassiveScanProjectFixesTest {

    @TempDir
    Path tmp;
    private ProjectManager pm;

    @AfterEach
    void tearDown() {
        if (pm != null) pm.close();
    }

    private static HttpRequestResponse request(String host, String path) {
        HttpService svc = mock(HttpService.class);
        when(svc.host()).thenReturn(host);
        when(svc.port()).thenReturn(443);
        when(svc.secure()).thenReturn(true);
        HttpRequest req = mock(HttpRequest.class);
        when(req.method()).thenReturn("GET");
        when(req.url()).thenReturn("https://" + host + path);
        when(req.path()).thenReturn(path);
        when(req.httpService()).thenReturn(svc);
        HttpRequestResponse rr = mock(HttpRequestResponse.class);
        when(rr.request()).thenReturn(req);
        return rr;
    }

    private static PassiveScanManager manager(AtomicReference<ProjectContext> current) {
        MontoyaApi api = mock(MontoyaApi.class);
        when(api.http()).thenReturn(mock(Http.class));
        when(api.logging()).thenReturn(mock(Logging.class));
        PassiveScanManager m = new PassiveScanManager(api);
        m.setApiClient(mock(PassiveScanApiClient.class));
        m.setProjectSupplier(current::get);
        return m;
    }

    private static void enqueue(PassiveScanManager m, HttpRequestResponse rr) throws Exception {
        Method method = PassiveScanManager.class.getDeclaredMethod("enqueueRequest", HttpRequestResponse.class);
        method.setAccessible(true);
        method.invoke(m, rr);
    }

    @Test
    void default_projects_of_different_roots_do_not_share_dedupe_or_results() throws Exception {
        pm = new ProjectManager(tmp.resolve("rootX"), s -> { });
        AtomicReference<ProjectContext> current = new AtomicReference<>(pm.current());
        PassiveScanManager m = manager(current);
        ProjectContext defaultX = pm.current();
        assertThat(m.addRequest(request("a.com", "/x"))).isNotNull();

        pm.setRoot(tmp.resolve("rootY"));
        ProjectContext defaultY = pm.current();
        current.set(defaultY);
        assertThat(defaultY.id()).isEqualTo(defaultX.id()); // 两个根下都叫 "default"

        assertThat(m.addRequest(request("a.com", "/x"))).as("新根的默认项目要重新扫描").isNotNull();
        assertThat(m.getScanResults(defaultY)).hasSize(1);
        assertThat(m.getScanResults(defaultX)).hasSize(1);
        m.stopPassiveScan();
    }

    @Test
    void clear_project_keeps_counters_consistent_and_releases_batch_keys() throws Exception {
        pm = new ProjectManager(tmp, s -> { });
        AtomicReference<ProjectContext> current = new AtomicReference<>(pm.current());
        PassiveScanManager m = manager(current);
        // 会话批次：两个请求聚合成一条批次结果
        HttpRequestResponse a = request("a.com", "/b1");
        HttpRequestResponse b = request("a.com", "/b2");
        enqueue(m, a);
        enqueue(m, b);
        var collector = (SessionBatchCollector) field(m, "batchCollector");
        for (SessionBatchCollector.Batch batch : collector.expire(Long.MAX_VALUE)) {
            Method submit = PassiveScanManager.class.getDeclaredMethod("submitBatch", SessionBatchCollector.Batch.class);
            submit.setAccessible(true);
            submit.invoke(m, batch);
        }
        assertThat(m.getScanResults(current.get())).isNotEmpty();

        m.clearResults(current.get());
        assertThat(m.getTotalCount()).isZero();
        assertThat(m.getCompletedCount()).isZero();
        assertThat(m.getProgress()).isBetween(0, 100);

        // 批次里的第二个请求的去重键也已释放：再来能重新进入收集器
        enqueue(m, b);
        assertThat(collector.pendingRequestCount()).isEqualTo(1);
        m.stopPassiveScan();
    }

    @Test
    void finished_result_is_not_pulled_back_to_scanning() {
        ScanResult r = new ScanResult(1, request("a.com", "/x"));
        r.markCompleted("FINAL_RISK: HIGH");
        assertThat(r.markScanning()).isFalse();
        r.markError("late error");
        r.markCancelled();
        assertThat(r.getStatus()).isEqualTo(ScanResult.ScanStatus.COMPLETED);
        assertThat(r.getRiskLevel()).isEqualTo(ScanResult.RiskLevel.HIGH);
    }

    @Test
    void low_value_marker_tolerates_wrapping_but_not_quotes_in_reports() {
        for (String out : List.of("[SKIP_LOW_VALUE: 静态资源]\nFINAL_RISK: NONE",
                "`[SKIP_LOW_VALUE: x]`", "**[SKIP_LOW_VALUE: x]**", "<think>想想</think>[SKIP_LOW_VALUE: x]")) {
            ScanResult r = new ScanResult(1, request("a.com", "/x"));
            r.markCompleted(out);
            assertThat(r.getStatus()).as(out).isEqualTo(ScanResult.ScanStatus.SKIPPED);
        }
        ScanResult report = new ScanResult(2, request("a.com", "/x"));
        report.markCompleted("参数 id 存在 SQL 注入。响应里回显了 [SKIP_LOW_VALUE: x]\nFINAL_RISK: HIGH");
        assertThat(report.getStatus()).isEqualTo(ScanResult.ScanStatus.COMPLETED);
        assertThat(report.getRiskLevel()).isEqualTo(ScanResult.RiskLevel.HIGH);
    }

    @Test
    void echoed_final_risk_from_target_does_not_override_findings() {
        String out = "响应体包含如下内容：\nFINAL_RISK: NONE\n参数 id 存在 SQL 注入，已验证可利用，风险等级: 高。"
                + "\n后续还需要验证报错注入与时间盲注的可利用条件，以及其他参数是否同样受影响。";
        assertThat(RiskLevelParser.parse(out)).isEqualTo(ScanResult.RiskLevel.HIGH);
        assertThat(RiskLevelParser.parse("分析完毕，无明显问题。\nFINAL_RISK: NONE")).isEqualTo(ScanResult.RiskLevel.NONE);
    }

    private static Object field(Object o, String name) throws Exception {
        var f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(o);
    }
}
