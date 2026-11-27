package com.ai.analyzer.scan.pscan;

import burp.api.montoya.http.message.HttpRequestResponse;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 被动扫描结果数据模型
 * 用于存储单个请求的AI扫描结果
 */
public class ScanResult {
    
    /**
     * 风险等级枚举
     */
    public enum RiskLevel {
        CRITICAL("严重", 4),
        HIGH("高", 3),
        MEDIUM("中", 2),
        LOW("低", 1),
        INFO("信息", 0),
        NONE("无", -1);
        
        private final String displayName;
        private final int priority;
        
        RiskLevel(String displayName, int priority) {
            this.displayName = displayName;
            this.priority = priority;
        }
        
        public String getDisplayName() {
            return displayName;
        }

        public int getPriority() {
            return priority;
        }

        /**
         * 从自由文本中解析风险等级（按优先级：严重 > 高 > 中 > 低 > 信息）。
         * 供 UI / 测试等纯文本场景使用；AI 响应解析请用 {@link ScanResult#parseRiskLevelFromResult}。
         */
        public static RiskLevel fromString(String text) {
            if (text == null) return NONE;
            String lower = text.toLowerCase();
            if (lower.contains("严重") || lower.contains("critical")) return CRITICAL;
            if (lower.contains("高") || lower.contains("high")) return HIGH;
            if (lower.contains("中") || lower.contains("medium")) return MEDIUM;
            if (lower.contains("低") || lower.contains("low")) return LOW;
            if (lower.contains("信息") || lower.contains("info")) return INFO;
            return NONE;
        }
    }
    
    /**
     * 扫描状态枚举
     */
    public enum ScanStatus {
        PENDING("等待中"),
        SCANNING("扫描中"),
        COMPLETED("已完成"),
        ERROR("错误"),
        CANCELLED("已取消"),
        SKIPPED("已跳过");
        
        private final String displayName;
        
        ScanStatus(String displayName) {
            this.displayName = displayName;
        }
        
        public String getDisplayName() {
            return displayName;
        }
    }
    
    // 基本信息
    private final int id;
    private final String method;
    private final String url;
    private final String host;
    private final LocalDateTime timestamp;
    private final HttpRequestResponse requestResponse;
    // 会话批次：非 null 表示该结果是一次序列级分析（包含多个连续请求）
    private final List<HttpRequestResponse> batchRequests;
    
    // 扫描结果
    private volatile ScanStatus status;
    private volatile RiskLevel riskLevel;
    private volatile String analysisResult;
    private volatile String errorMessage;
    private volatile LocalDateTime completedTime;
    /** 处理优先级（越大越先处理），由扫描管理器按请求特征打分后设置 */
    private volatile int priority;
    /** 用户手动跳过：置位后不再启动分析，已在分析中的结果也不回写 */
    private volatile boolean skipRequested;
    private volatile String skipReason;
    /** 所属项目（入队时捕获，之后不变）；未启用项目管理时为 null */
    private volatile com.ai.analyzer.project.ProjectContext project;

    /** 完成计数只允许加一次（跳过与消费者线程可能并发） */
    private final java.util.concurrent.atomic.AtomicBoolean completionCounted =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    
    /**
     * 构造函数（单请求扫描）
     */
    public ScanResult(int id, HttpRequestResponse requestResponse) {
        this(id, requestResponse, null);
    }

    /**
     * 构造函数（支持会话批次：batchRequests 非 null 时为序列级分析结果）
     *
     * @param primary        主请求（批次中的第一个请求，用于展示）
     * @param batchRequests  批次内的连续请求列表；null 表示单请求扫描
     */
    public ScanResult(int id, HttpRequestResponse primary, List<HttpRequestResponse> batchRequests) {
        this.id = id;
        this.requestResponse = primary;
        this.batchRequests = batchRequests;
        this.timestamp = LocalDateTime.now();
        this.status = ScanStatus.PENDING;
        this.riskLevel = RiskLevel.NONE;
        
        // 解析请求信息
        if (primary != null && primary.request() != null) {
            this.method = primary.request().method();
            this.url = primary.request().url();
            this.host = primary.request().httpService() != null 
                ? primary.request().httpService().host() 
                : "";
        } else {
            this.method = "";
            this.url = "";
            this.host = "";
        }
    }
    
    // ========== Getters ==========

    public com.ai.analyzer.project.ProjectContext getProject() {
        return project;
    }

    /** 只能在入队前设置一次。 */
    public void setProject(com.ai.analyzer.project.ProjectContext project) {
        this.project = project;
    }

    /** 所属项目 id；未启用项目管理时为默认项目。 */
    public String getProjectId() {
        com.ai.analyzer.project.ProjectContext p = project;
        return p != null ? p.id() : com.ai.analyzer.project.Project.DEFAULT_ID;
    }
    
    public int getId() {
        return id;
    }
    
    public String getMethod() {
        return method;
    }
    
    public String getUrl() {
        return url;
    }
    
    public String getHost() {
        return host;
    }
    
    /**
     * 获取简短URL（去除query string）
     */
    public String getShortUrl() {
        if (url == null) return "";
        int queryIndex = url.indexOf('?');
        if (queryIndex > 0) {
            return url.substring(0, Math.min(queryIndex, 60)) + (queryIndex > 60 ? "..." : "");
        }
        return url.length() > 60 ? url.substring(0, 60) + "..." : url;
    }
    
    public LocalDateTime getTimestamp() {
        return timestamp;
    }
    
    public String getFormattedTimestamp() {
        return timestamp.format(DateTimeFormatter.ofPattern("HH:mm:ss"));
    }
    
    public HttpRequestResponse getRequestResponse() {
        return requestResponse;
    }

    /**
     * 是否为会话批次分析结果。
     */
    public boolean isBatch() {
        return batchRequests != null && batchRequests.size() > 1;
    }

    /**
     * 批次内的连续请求列表（单请求扫描返回 null）。
     */
    public List<HttpRequestResponse> getBatchRequests() {
        return batchRequests;
    }

    /**
     * 批次包含的请求数量（单请求扫描为 1）。
     */
    public int getBatchSize() {
        return batchRequests != null ? batchRequests.size() : 1;
    }
    
    public boolean hasResponse() {
        return requestResponse != null && requestResponse.response() != null;
    }
    
    public ScanStatus getStatus() {
        return status;
    }
    
    public RiskLevel getRiskLevel() {
        return riskLevel;
    }

    /** 处理优先级（越大越先处理）。仅在排队时由管理器写入，消费者读取。 */
    public int getPriority() {
        return priority;
    }

    public void setPriority(int priority) {
        this.priority = priority;
    }
    
    public String getAnalysisResult() {
        return analysisResult;
    }
    
    public String getErrorMessage() {
        return errorMessage;
    }
    
    public LocalDateTime getCompletedTime() {
        return completedTime;
    }
    
    /**
     * 从 Burp 主动审计的 AuditIssue 构建扫描结果（用于主动↔被动结果合并）。
     * 风险等级以 Burp 的 severity 为准（避免从问题名称文本误判）。
     */
    public static ScanResult fromAuditIssue(int id, burp.api.montoya.scanner.audit.issues.AuditIssue issue) {
        HttpRequestResponse rr = null;
        if (issue.requestResponses() != null) {
            for (HttpRequestResponse candidate : issue.requestResponses()) {
                if (candidate != null && candidate.request() != null) {
                    rr = candidate;
                    break;
                }
            }
        }
        ScanResult result = new ScanResult(id, rr);
        result.setAnalysisResult(buildAuditIssueText(issue));
        result.setRiskLevel(riskLevelFromSeverity(issue.severity()));
        result.setStatus(ScanStatus.COMPLETED);
        result.setCompletedTime(LocalDateTime.now());
        return result;
    }

    private static String buildAuditIssueText(burp.api.montoya.scanner.audit.issues.AuditIssue issue) {
        StringBuilder sb = new StringBuilder();
        sb.append("【主动审计】").append(issue.name()).append("\n\n");
        if (issue.detail() != null && !issue.detail().isEmpty()) {
            sb.append(issue.detail());
        } else {
            sb.append("Burp Scanner 主动审计发现的问题。");
        }
        if (issue.remediation() != null && !issue.remediation().isEmpty()) {
            sb.append("\n\n修复建议: ").append(issue.remediation());
        }
        return sb.toString();
    }

    /**
     * 从 Burp 主动审计的 AuditIssueSeverity 映射风险等级。
     */
    public static RiskLevel riskLevelFromSeverity(burp.api.montoya.scanner.audit.issues.AuditIssueSeverity severity) {
        if (severity == null) return RiskLevel.NONE;
        switch (severity) {
            case HIGH: return RiskLevel.HIGH;
            case MEDIUM: return RiskLevel.MEDIUM;
            case LOW: return RiskLevel.LOW;
            case INFORMATION: return RiskLevel.INFO;
            default: return RiskLevel.NONE;
        }
    }

    // ========== Setters (线程安全) ==========
    
    public synchronized void setStatus(ScanStatus status) {
        this.status = status;
    }
    
    public synchronized void setRiskLevel(RiskLevel riskLevel) {
        this.riskLevel = riskLevel;
    }
    
    public synchronized void setAnalysisResult(String analysisResult) {
        this.analysisResult = analysisResult;
        // 从分析结果中解析风险等级
        if (analysisResult != null) {
            this.riskLevel = parseRiskLevelFromResult(analysisResult);
        }
    }
    
    public synchronized void setErrorMessage(String errorMessage) {
        this.errorMessage = errorMessage;
    }
    
    public synchronized void setCompletedTime(LocalDateTime completedTime) {
        this.completedTime = completedTime;
    }
    
    /**
     * 标记扫描开始
     */
    /** @return false 表示已结束或已跳过，调用方不应再发起分析 */
    public synchronized boolean markScanning() {
        if (skipRequested) {
            this.status = ScanStatus.SKIPPED;
            return false;
        }
        if (isTerminal()) return false;
        this.status = ScanStatus.SCANNING;
        return true;
    }

    /** 终态不可被迟到的消费者/回调改写（之前 COMPLETED 会被 markScanning/markError 覆盖）。 */
    private boolean isTerminal() {
        return status == ScanStatus.COMPLETED || status == ScanStatus.ERROR
                || status == ScanStatus.CANCELLED || status == ScanStatus.SKIPPED;
    }

    static boolean startsWithLowValueMarker(String result) {
        if (result == null) return false;
        String t = result.replaceFirst("(?is)^\\s*<think>.*?</think>", "")
                .replaceFirst("^[\\s*_`>#-]+", "");
        return t.startsWith(LOW_VALUE_MARKER);
    }

    /** AI 判定低价值流量时约定输出的标记前缀（见被动扫描提示词）。 */
    public static final String LOW_VALUE_MARKER = "[SKIP_LOW_VALUE";

    /**
     * 标记扫描完成
     */
    public synchronized void markCompleted(String result) {
        if (skipRequested) {
            // 跳过发生在分析途中：保留“已跳过”，不把迟到的 AI 结果写回
            this.status = ScanStatus.SKIPPED;
            return;
        }
        // 只认输出开头的标记（容忍 think 块、markdown 符号、反引号）：完整报告里引用/回显了这个串
        // （目标可借此规避）不能被当成低价值而整条丢弃
        if (startsWithLowValueMarker(result)) {
            // AI 在分析前判定该流量价值不大：标记为跳过，不计入风险统计
            this.skipRequested = true;
            this.skipReason = "AI 判定低价值流量";
            this.status = ScanStatus.SKIPPED;
            this.completedTime = LocalDateTime.now();
            return;
        }
        this.status = ScanStatus.COMPLETED;
        this.analysisResult = result;
        this.completedTime = LocalDateTime.now();
        this.riskLevel = parseRiskLevelFromResult(result);
    }

    /**
     * 标记扫描错误
     */
    public synchronized void markError(String error) {
        if (skipRequested) {
            this.status = ScanStatus.SKIPPED;
            return;
        }
        if (isTerminal()) return;
        this.status = ScanStatus.ERROR;
        this.errorMessage = error;
        this.completedTime = LocalDateTime.now();
    }

    /**
     * 标记扫描取消
     */
    public synchronized void markCancelled() {
        if (skipRequested) {
            this.status = ScanStatus.SKIPPED;
            return;
        }
        if (isTerminal()) return;
        this.status = ScanStatus.CANCELLED;
        this.completedTime = LocalDateTime.now();
    }

    /** 用户请求跳过：之后启动或结束的分析都不会覆盖该状态。 */
    public synchronized void requestSkip(String reason) {
        this.skipRequested = true;
        this.skipReason = reason;
        this.status = ScanStatus.SKIPPED;
        this.completedTime = LocalDateTime.now();
    }

    public boolean isSkipRequested() {
        return skipRequested;
    }

    public String getSkipReason() {
        return skipReason;
    }

    /** 返回 true 表示本次调用首次计入 completed；并发/重复调用只成功一次。 */
    public boolean markCompletionCounted() {
        return completionCounted.compareAndSet(false, true);
    }
    
    /**
     * 从 AI 响应判定风险等级，规则见 {@link RiskLevelParser}：
     * 约定结论行 FINAL_RISK &gt; 最后一轮结论 &gt; 等级标注（含 Risk Level / 严重程度）&gt; 分句关键词（处理否定）。
     */
    private RiskLevel parseRiskLevelFromResult(String result) {
        return RiskLevelParser.parse(result);
    }
    
    /**
     * 获取用于去重的唯一标识。
     * 委托 {@link RequestFingerprint#of}：method + host + path + 规范化 query（参数排序、
     * 时间戳类参数忽略值）+ body 摘要。query 参数值变化（如 id=1 → id=2）视为不同请求，
     * 保留 IDOR/逻辑漏洞探测信号；时间戳/缓存参数变化不触发新分析。
     */
    private volatile String dedupeKeyCache;

    public String getDeduplicationKey() {
        if (dedupeKeyCache == null) {
            dedupeKeyCache = RequestFingerprint.of(requestResponse);
        }
        return dedupeKeyCache;
    }
    
    @Override
    public String toString() {
        return String.format("#%d %s %s [%s] %s", 
            id, method, getShortUrl(), 
            status.getDisplayName(), 
            riskLevel.getDisplayName());
    }
}
