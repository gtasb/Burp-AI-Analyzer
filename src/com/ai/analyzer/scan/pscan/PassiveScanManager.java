package com.ai.analyzer.scan.pscan;

import burp.api.montoya.MontoyaApi;
import burp.api.montoya.core.ToolType;
import burp.api.montoya.http.handler.*;
import burp.api.montoya.http.message.HttpRequestResponse;

import burp.api.montoya.core.Registration;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.BiConsumer;

/**
 * 被动扫描管理器 - 生产者消费者模型
 * 
 * 架构设计：
 * 1. 生产者：HttpHandler 监听所有 HTTP 流量，实时将新请求放入队列
 * 2. 消费者：多线程从队列中取请求进行 AI 安全分析
 * 3. 队列：BlockingQueue 实现线程安全的生产者-消费者通信
 * 
 * 使用流程：
 * 1. 调用 startPassiveScan() 开启被动扫描
 * 2. 流量自动进入队列并被消费者扫描
 * 3. 调用 stopPassiveScan() 停止被动扫描
 */
public class PassiveScanManager {
    
    // ========== 配置 ==========
    private static final int DEFAULT_THREAD_COUNT = 5;
    private static final int MAX_THREAD_COUNT = 50;
    private static final int MIN_THREAD_COUNT = 1;
    private static final int QUEUE_CAPACITY = 1000; // 队列容量
    private static final int DEFAULT_HOST_RATE_LIMIT = 20; // 每 Host 每秒最大入队请求数
    private static final int DEFAULT_BATCH_MAX_REQUESTS = 8; // 会话批次满多少请求触发分析
    private static final long DEFAULT_BATCH_WINDOW_MS = 30_000; // 会话窗口空闲多久触发分析

    /**
     * 允许进入被动扫描的 Burp 工具来源。默认只接收 Proxy（浏览器）流量，
     * 保持历史行为；Repeater/Scanner(Crawler)/Intruder/Extensions 由设置在设置页勾选。
     */
    private final Set<ToolType> enabledToolSources = ConcurrentHashMap.newKeySet();
    
    // ========== 核心组件 ==========
    private final MontoyaApi api;
    private PassiveScanApiClient apiClient;
    
    // ========== 生产者-消费者模型 ==========
    // 请求队列（生产者放入，消费者取出）：优先级队列，高价值请求先被分析
    private final BlockingQueue<ScanResult> scanQueue = new PriorityBlockingQueue<>(
            QUEUE_CAPACITY,
            java.util.Comparator.comparingInt(ScanResult::getPriority).reversed()
                    .thenComparingInt(ScanResult::getId));
    
    // 消费者线程池
    private ExecutorService consumerExecutor;
    private int threadCount = DEFAULT_THREAD_COUNT;

    /** 图谱观测串行执行：避免在 Burp 的 HTTP handler 线程同步写多条 SQLite 事务 */
    private final ExecutorService graphObserveExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "graph-observe");
        t.setDaemon(true);
        return t;
    });
    private final AtomicInteger graphObservePending = new AtomicInteger();
    private static final int GRAPH_OBSERVE_QUEUE_CAPACITY = 2000;
    
    // HTTP 处理器注册（用于注销）
    private HttpHandler httpHandler;
    private Registration httpHandlerRegistration;
    
    // ========== 状态管理 ==========
    private final AtomicBoolean isRunning = new AtomicBoolean(false);
    private final AtomicBoolean cancelFlag = new AtomicBoolean(false);
    private final AtomicInteger completedCount = new AtomicInteger(0);
    private final AtomicInteger totalCount = new AtomicInteger(0);
    private final AtomicInteger queuedCount = new AtomicInteger(0); // 队列中等待的数量
    
    // ========== 扫描结果 ==========
    private final List<ScanResult> scanResults = Collections.synchronizedList(new ArrayList<>());
    private final Set<String> scannedKeys = Collections.synchronizedSet(new HashSet<>());
    /** 已见过的端点（method|path），用于「新端点优先」打分 */
    private final Set<String> seenEndpoints = Collections.synchronizedSet(new HashSet<>());
    private final AtomicInteger nextId = new AtomicInteger(1);

    // ========== 成本控制 ==========
    // L4 Host 限流：每 Host 每秒入队上限，防止单站点高频流量打爆队列/API 配额
    private HostRateLimiter hostRateLimiter = new HostRateLimiter(DEFAULT_HOST_RATE_LIMIT);
    private final AtomicInteger rateLimitedCount = new AtomicInteger(0); // 被限流丢弃的请求数

    // L3 会话批次：连续流量按会话聚合，一次 LLM 调用做序列级（逻辑漏洞）分析
    private SessionBatchCollector batchCollector =
            new SessionBatchCollector(DEFAULT_BATCH_MAX_REQUESTS, DEFAULT_BATCH_WINDOW_MS);
    private ScheduledExecutorService batchScheduler; // 过期窗口扫描（1 秒间隔）
    
    // ========== 回调函数 ==========
    private Consumer<ScanResult> onResultUpdated;
    private Consumer<ScanResult> onHighRiskResult;
    private Consumer<String> onStatusChanged;
    private Consumer<Integer> onProgressChanged;
    private Consumer<ScanResult> onNewRequestQueued; // 新请求入队回调
    /**
     * 流式输出回调：(结果 id, 增量文本)。
     *
     * <p>必须带上结果 id：消费者线程池有多个线程并发扫描，共用一个「当前流式结果」字段
     * 会互相覆盖，导致 A 请求的输出被丢弃或串到 B 请求的界面上。
     */
    private BiConsumer<Integer, String> onStreamingChunk;
    
    /** 当前项目来源；未设置时不区分项目（单测与旧调用方）。 */
    private volatile java.util.function.Supplier<com.ai.analyzer.project.ProjectContext> projectSupplier = () -> null;

    public void setProjectSupplier(java.util.function.Supplier<com.ai.analyzer.project.ProjectContext> supplier) {
        this.projectSupplier = supplier != null ? supplier : () -> null;
        if (apiClient != null) apiClient.setProjectSupplier(this.projectSupplier);
    }

    private com.ai.analyzer.project.ProjectContext currentProject() {
        try {
            return projectSupplier.get();
        } catch (Exception e) {
            return null;
        }
    }

    /** 去重/端点键按项目隔离：A 项目扫过的接口在 B 项目里仍要扫。 */
    private static String scoped(com.ai.analyzer.project.ProjectContext ctx, String key) {
        return ctx == null || key == null ? key : projectKey(ctx) + "|" + key;
    }

    /**
     * 项目实例的键：不同工作区根下的默认项目 id 都是 "default"，只按 id 会让换根前后的去重/批次互相污染。
     * 数据目录在同一时刻唯一对应一个打开的项目。
     */
    static String projectKey(com.ai.analyzer.project.ProjectContext ctx) {
        return ctx.dataDir().toString();
    }

    /** 释放一个结果占用的全部去重键（批次要释放每个请求的键）。 */
    private void releaseKeys(ScanResult r) {
        try {
            List<HttpRequestResponse> requests = r.isBatch() && r.getBatchRequests() != null
                    ? r.getBatchRequests() : java.util.Collections.singletonList(r.getRequestResponse());
            for (HttpRequestResponse rr : requests) {
                if (rr != null) scannedKeys.remove(scoped(r.getProject(), RequestFingerprint.of(rr)));
            }
            if (r.getRequestResponse() != null) {
                scannedKeys.remove(scoped(r.getProject(), r.getDeduplicationKey()));
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * 构造函数
     */
    public PassiveScanManager(MontoyaApi api) {
        this.api = api;
        this.apiClient = new PassiveScanApiClient(api);
        this.enabledToolSources.add(ToolType.PROXY);
    }

    /**
     * 设置进入被动扫描的 Burp 工具来源。空集合按 Proxy 处理（避免误配置后完全静默）。
     */
    public void setToolSources(Collection<ToolType> sources) {
        enabledToolSources.clear();
        if (sources != null) {
            enabledToolSources.addAll(sources);
        }
        if (enabledToolSources.isEmpty()) {
            enabledToolSources.add(ToolType.PROXY);
        }
        logInfo("被动扫描流量来源: " + enabledToolSources);
    }

    /** 当前启用的流量来源（副本）。 */
    public Set<ToolType> getToolSources() {
        return new LinkedHashSet<>(enabledToolSources);
    }

    /** 判断某个 Burp 工具来源是否允许进入被动扫描。 */
    public static boolean isToolSourceEnabled(Set<ToolType> enabled, ToolType source) {
        return source != null && enabled != null && enabled.contains(source);
    }

    /** 解析设置文件中的来源列表（未知名称忽略；空则回退 Proxy）。 */
    public static Set<ToolType> parseToolSources(String value) {
        Set<ToolType> sources = new LinkedHashSet<>();
        if (value != null) {
            for (String part : value.split("[,;\\s]+")) {
                if (part.isBlank()) continue;
                try {
                    sources.add(ToolType.valueOf(part.trim().toUpperCase(Locale.ROOT)));
                } catch (IllegalArgumentException ignored) {
                }
            }
        }
        if (sources.isEmpty()) {
            sources.add(ToolType.PROXY);
        }
        return sources;
    }

    /** 序列化为设置文件用的 CSV；空集合按 Proxy 保存。 */
    public static String formatToolSources(Collection<ToolType> sources) {
        if (sources == null || sources.isEmpty()) {
            return ToolType.PROXY.name();
        }
        return sources.stream().map(ToolType::name).collect(java.util.stream.Collectors.joining(","));
    }
    
    // ========== 配置方法 ==========
    
    public void setThreadCount(int count) {
        this.threadCount = Math.max(MIN_THREAD_COUNT, Math.min(MAX_THREAD_COUNT, count));
        logInfo("消费者线程数设置为: " + this.threadCount);
    }
    
    public int getThreadCount() {
        return threadCount;
    }

    /**
     * 设置每 Host 每秒最大入队请求数（L4 限流）。
     */
    public void setHostRateLimit(int maxPerSecond) {
        this.hostRateLimiter = new HostRateLimiter(maxPerSecond);
        logInfo("Host 限流设置为: " + maxPerSecond + " req/s");
    }

    public int getHostRateLimit() {
        return hostRateLimiter != null ? hostRateLimiter.maxPerSecond() : DEFAULT_HOST_RATE_LIMIT;
    }

    public int getRateLimitedCount() {
        return rateLimitedCount.get();
    }

    /**
     * 配置会话批次参数（L3）。
     *
     * @param maxRequests 批次满多少请求触发分析（至少 1）
     * @param windowMs    窗口空闲多久触发分析（毫秒，至少 1）
     */
    public void setBatchConfig(int maxRequests, long windowMs) {
        this.batchCollector = new SessionBatchCollector(maxRequests, windowMs);
        logInfo("会话批次参数设置为: " + maxRequests + " 请求 / " + windowMs + "ms 窗口");
    }

    public SessionBatchCollector getBatchCollector() {
        return batchCollector;
    }
    
    public void setApiClient(PassiveScanApiClient apiClient) {
        if (apiClient != null) apiClient.setProjectSupplier(projectSupplier);
        this.apiClient = apiClient;
    }
    
    public PassiveScanApiClient getApiClient() {
        return apiClient;
    }
    
    // ========== 回调设置 ==========
    
    public void setOnResultUpdated(Consumer<ScanResult> callback) {
        this.onResultUpdated = callback;
    }

    /**
     * 注册高危结果回调：单请求分析完成且风险等级为 HIGH/CRITICAL 时触发一次，
     * 用于被动 → 主动协作（自动进入主动审计队列）。
     */
    public void setOnHighRiskResult(Consumer<ScanResult> callback) {
        this.onHighRiskResult = callback;
    }
    
    public void setOnStatusChanged(Consumer<String> callback) {
        this.onStatusChanged = callback;
    }
    
    public void setOnProgressChanged(Consumer<Integer> callback) {
        this.onProgressChanged = callback;
    }
    
    public void setOnNewRequestQueued(Consumer<ScanResult> callback) {
        this.onNewRequestQueued = callback;
    }
    
    /**
     * 设置流式输出回调
     * @param callback 接收 (结果 id, 增量文本) 的回调函数
     */
    public void setOnStreamingChunk(BiConsumer<Integer, String> callback) {
        this.onStreamingChunk = callback;
    }

    // ========== 生产者-消费者核心方法 ==========
    
    /**
     * 开始被动扫描
     * 启动生产者（HTTP监听）和消费者（扫描线程池）
     */
    public void startPassiveScan() {
        if (isRunning.get()) {
            logInfo("被动扫描已在运行中");
            return;
        }

        logInfo("========== 启动被动扫描（生产者-消费者模型）==========");

        // 1. 先启动生产者（HTTP监听）：抛异常时消费者/调度器还没起来，
        //    isRunning 也未置位，勾选框的补偿逻辑能干净回滚
        startProducer();

        // 重置本轮计数（结果列表保留；total/completed 只描述本次运行）
        isRunning.set(true);
        cancelFlag.set(false);
        completedCount.set(0);
        queuedCount.set(0);
        totalCount.set(0);

        // 2. 启动消费者线程池
        startConsumers();

        // 3. 启动会话批次调度器（过期窗口 → 提交分析）
        startBatchScheduler();

        // 注意：不加载历史记录，只扫描开启后新到达的流量
        // （原 loadExistingHistory() 已移除，符合“仅扫描新增流量”的设计）
        
        notifyStatusChanged("被动扫描已启动 - 仅监听 Proxy 流量，等待请求…");
        logInfo("被动扫描已启动，等待新流量...（来源: " + enabledToolSources + "）");
    }
    
    /**
     * 停止被动扫描
     */
    public void stopPassiveScan() {
        if (!isRunning.get()) {
            return;
        }
        
        logInfo("========== 停止被动扫描 ==========");
        
        // 设置停止标志
        isRunning.set(false);
        cancelFlag.set(true);
        // 真正取消在途 LLM/工具调用（ReActAgentRuntime 持有订阅）
        try {
            if (apiClient != null) apiClient.cancelInFlight();
        } catch (Exception ignored) {
        }
        
        // 1. 停止生产者（注销 HTTP 处理器）
        stopProducer();

        // 2. 停止会话批次调度器并丢弃残留批次
        stopBatchScheduler();

        // 3. 停止消费者
        stopConsumers();
        
        // 4. 清空队列
        scanQueue.clear();
        queuedCount.set(0);
        
        // 5. 标记未完成的任务为取消
        markPendingAsCancelled();
        
        notifyStatusChanged("被动扫描已停止");
        logInfo("被动扫描已停止");
    }
    
    /**
     * 启动生产者 - 注册 HTTP 处理器监听所有流量
     */
    private void startProducer() {
        httpHandler = new HttpHandler() {
            @Override
            public RequestToBeSentAction handleHttpRequestToBeSent(HttpRequestToBeSent requestToBeSent) {
                // 请求发送前不处理
                return RequestToBeSentAction.continueWith(requestToBeSent);
            }
            
            @Override
            public ResponseReceivedAction handleHttpResponseReceived(HttpResponseReceived responseReceived) {
                if (isRunning.get() && !cancelFlag.get()) {
                    try {
                        // 只扫描设置页勾选的 Burp 工具来源（默认仅 Proxy）。
                        // 不勾选 Extensions 可避免插件自身请求触发分析死循环。
                        ToolType source = responseReceived.toolSource() != null
                                ? responseReceived.toolSource().toolType() : null;
                        if (!isToolSourceEnabled(enabledToolSources, source)) {
                            return ResponseReceivedAction.continueWith(responseReceived);
                        }
                        
                        HttpRequestResponse requestResponse = HttpRequestResponse.httpRequestResponse(
                            responseReceived.initiatingRequest(),
                            responseReceived
                        );
                        enqueueRequest(requestResponse);
                    } catch (Exception e) {
                        logError("处理响应时出错: " + e.getMessage());
                    }
                }
                return ResponseReceivedAction.continueWith(responseReceived);
            }
        };
        
        // 注册 HTTP 处理器，保存 Registration 以便后续注销
        httpHandlerRegistration = api.http().registerHttpHandler(httpHandler);
        logInfo("生产者已启动 - HTTP 监听器已注册");
    }
    
    /**
     * 停止生产者 - 注销 HTTP 处理器
     */
    private void stopProducer() {
        if (httpHandlerRegistration != null) {
            try {
                httpHandlerRegistration.deregister();
            } catch (Exception e) {
                logError("注销 HTTP 处理器失败: " + e.getMessage());
            }
            httpHandlerRegistration = null;
        }
        httpHandler = null;
        logInfo("生产者已停止");
    }
    
    /**
     * 启动消费者线程池
     */
    private void startConsumers() {
        consumerExecutor = Executors.newFixedThreadPool(threadCount, r -> {
            Thread t = new Thread(r);
            t.setName("PassiveScan-Consumer-" + t.getId());
            t.setDaemon(true);
            return t;
        });
        
        // 启动消费者任务
        for (int i = 0; i < threadCount; i++) {
            consumerExecutor.submit(this::consumerTask);
        }
        
        logInfo("消费者已启动 - " + threadCount + " 个扫描线程");
    }

    /**
     * 启动会话批次调度器：每秒扫描过期窗口（空闲超时未满批次的会话）并提交分析。
     */
    private void startBatchScheduler() {
        batchScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r);
            t.setName("PassiveScan-BatchScheduler");
            t.setDaemon(true);
            return t;
        });
        batchScheduler.scheduleAtFixedRate(() -> {
            try {
                for (SessionBatchCollector.Batch batch : batchCollector.expire(System.currentTimeMillis())) {
                    submitBatch(batch);
                }
                // 会话窗口未到期时也要让用户看到“流量已收到”，否则低流量下界面长时间无反馈
                int pending = batchCollector.pendingRequestCount();
                if (pending > 0) {
                    notifyStatusChanged("被动扫描中 - 已收集 " + pending + " 个请求，等待会话窗口到期…");
                }
            } catch (Exception e) {
                logError("批次调度异常: " + e.getMessage());
            }
        }, 1, 1, TimeUnit.SECONDS);
        logInfo("会话批次调度器已启动");
    }

    /**
     * 停止批次调度器并丢弃所有未提交的窗口批次。
     */
    private void stopBatchScheduler() {
        if (batchScheduler != null) {
            batchScheduler.shutdownNow();
            batchScheduler = null;
        }
        int dropped = batchCollector.pendingRequestCount();
        batchCollector.clear();
        if (dropped > 0) {
            logInfo("丢弃未完成的会话批次: " + dropped + " 个请求");
        }
    }
    
    /**
     * 停止消费者
     */
    private void stopConsumers() {
        if (consumerExecutor != null && !consumerExecutor.isShutdown()) {
            // 不在这里 awaitTermination：该方法由 EDT 的「停止扫描」直接调用，
            // 等待 5 秒会冻结整个 Burp UI。取消订阅后线程会自行退出。
            consumerExecutor.shutdownNow();
            consumerExecutor = null;
            logInfo("消费者已停止");
        }
    }
    
    /**
     * 消费者任务 - 从队列取请求进行扫描
     */
    private void consumerTask() {
        logInfo("消费者线程启动: " + Thread.currentThread().getName());
        
        while (isRunning.get() && !cancelFlag.get()) {
            try {
                // 从队列取请求（阻塞等待，超时1秒）
                ScanResult result = scanQueue.poll(1, TimeUnit.SECONDS);
                
                if (result == null) {
                    // 超时，继续等待
                    continue;
                }
                
                // 更新队列计数（stop 会清空队列，消费者可能已 poll 到元素，避免减成负数）
                queuedCount.updateAndGet(v -> v > 0 ? v - 1 : 0);
                
                // 检查是否已取消
                if (cancelFlag.get()) {
                    result.markCancelled();
                    notifyResultUpdated(result);
                    continue;
                }
                // 入队后（或刚 poll 到）被用户跳过：不发起分析
                if (result.isSkipRequested()) {
                    finishSkipped(result);
                    continue;
                }
                
                // 执行扫描
                scanRequest(result);
                
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                logError("消费者任务异常: " + e.getMessage());
            }
        }
        
        logInfo("消费者线程退出: " + Thread.currentThread().getName());
    }
    
    /**
     * 将请求放入扫描队列（生产者调用）
     */
    private void enqueueRequest(HttpRequestResponse requestResponse) {
        // 流量在到达时就归属项目：之后切换项目不改变它写入哪个图谱、算进哪个项目的结果
        final com.ai.analyzer.project.ProjectContext ctx = currentProject();
        // 项目设定了目标范围时，范围外的流量既不入图也不扫描
        if (ctx != null && !ctx.project().inScope(RequestFingerprint.hostOf(requestResponse))) {
            return;
        }
        // 资产图谱观测必须先于 L0 静态过滤：JS/CSS/source map 不送 LLM 扫描，
        // 但必须作为 RESOURCE 入图，用于前端指纹与接口推导。
        // 图片/字体/音视频/压缩包等静态二进制不产生有价值的图谱信息，直接跳过，
        // 避免爬虫/爆破时每个资源都写多条 SQLite 事务把图谱线程拖垮。
        // 放到后台单线程执行：每个请求要写多条 autocommit SQLite 事务，
        // 在 Burp 的流量线程同步执行会直接抬高代理延迟。
        boolean graphRelevant = !isGraphIrrelevantBinary(requestResponse);
        if (graphRelevant && graphObservePending.incrementAndGet() <= GRAPH_OBSERVE_QUEUE_CAPACITY) {
            graphObserveExecutor.submit(() -> {
                try {
                    if (ctx != null && !ctx.isClosed()) {
                        ctx.graph().observe(requestResponse);
                    }
                } catch (Exception ignored) {
                } finally {
                    graphObservePending.decrementAndGet();
                }
            });
        } else if (graphRelevant) {
            graphObservePending.decrementAndGet();
        }

        // L0 过滤静态资源（无需持锁，纯读操作）
        if (PassiveScanTask.shouldSkipRequest(requestResponse)) {
            return;
        }

        // L4 Host 限流：高频流量（同一 Host 短时间大量请求）在此丢弃。
        // 高频请求通常与已分析请求高度重复，损失可忽略；同时保护 LLM API 配额。
        String host = RequestFingerprint.hostOf(requestResponse);
        if (!hostRateLimiter.tryAcquire(host)) {
            rateLimitedCount.incrementAndGet();
            return;
        }

        // L1 精确去重：method|host|path|规范化query|body摘要。
        // 参数值变化（id=1→id=2）不重复丢弃，保留 IDOR/逻辑漏洞探测信号。
        String dedupeKey = scoped(ctx, RequestFingerprint.of(requestResponse));
        if (!scannedKeys.add(dedupeKey)) {
            return;
        }

        // L3 会话批次聚合：请求先进入会话窗口，满批次或窗口过期时打包为一次序列级分析。
        // 单请求在窗口空闲超时后也会以批次（1 个请求）形式提交，保证低流量场景不饿死。
        SessionBatchCollector.Batch fullBatch = batchCollector.add(ctx, requestResponse);
        if (fullBatch != null) {
            submitBatch(fullBatch);
        }
    }

    /**
     * 图片/字体/音视频等静态二进制：不建接口图谱；JS/CSS/source map 仍入图。
     * 压缩包（zip/gz/rar/7z/tar…）属于敏感资产，必须保留入图。
     */
    private static boolean isGraphIrrelevantBinary(HttpRequestResponse rr) {
        if (rr == null || rr.request() == null) return true;
        String url = rr.request().url();
        if (url == null) return true;
        String u = url.toLowerCase(Locale.ROOT);
        int cut = u.indexOf('?');
        if (cut > 0) u = u.substring(0, cut);
        cut = u.indexOf('#');
        if (cut > 0) u = u.substring(0, cut);
        return u.endsWith(".png") || u.endsWith(".jpg") || u.endsWith(".jpeg")
                || u.endsWith(".gif") || u.endsWith(".ico") || u.endsWith(".bmp")
                || u.endsWith(".webp") || u.endsWith(".svg")
                || u.endsWith(".woff") || u.endsWith(".woff2") || u.endsWith(".ttf")
                || u.endsWith(".eot") || u.endsWith(".otf")
                || u.endsWith(".mp3") || u.endsWith(".mp4") || u.endsWith(".webm")
                || u.endsWith(".wav") || u.endsWith(".avi") || u.endsWith(".flv")
                || u.endsWith(".wasm");
    }

    /**
     * 提交一个会话批次：创建批次 ScanResult 并入队（一次 LLM 调用分析整个序列）。
     */
    private void submitBatch(SessionBatchCollector.Batch batch) {
        if (batch == null || batch.requests.isEmpty()) return;
        HttpRequestResponse primary = batch.requests.get(0);
        ScanResult result = new ScanResult(nextId.getAndIncrement(), primary, batch.requests);
        result.setProject(batch.project);

        scanResults.add(result);
        totalCount.incrementAndGet();
        result.setPriority(computePriority(result));

        // PriorityBlockingQueue 无界且 offer 恒成功；用显式 size 检查保留「队列已满」回压，
        // 避免极端负载下无界堆积（L4 限流 + L1 去重已在前置削峰）。
        // 检查与入队必须原子，否则并发生产者可同时通过检查突破上限。
        boolean dropped = false;
        synchronized (scanQueue) {
            if (scanQueue.size() >= QUEUE_CAPACITY) {
                dropped = true;
            } else {
                scanQueue.offer(result);
                queuedCount.incrementAndGet();
            }
        }
        if (dropped) {
            logError("扫描队列已满，丢弃批次: " + result.getShortUrl());
            result.markError("队列已满");
            releaseKeys(result); // 没扫成，之后再遇到应重新扫描
            // 已计入 total，必须同时计入 completed 并通知 UI，否则进度永远到不了 100%
            completedCount.incrementAndGet();
            notifyResultUpdated(result);
            updateStatus();
            return;
        }
        if (onNewRequestQueued != null) {
            try {
                onNewRequestQueued.accept(result);
            } catch (Exception e) {
                logError("新请求回调异常: " + e.getMessage());
            }
        }
        updateStatus();
    }
    
    /**
     * 执行单个请求的扫描
     */
    private void scanRequest(ScanResult result) {
        try {
            // 标记为扫描中
            if (!result.markScanning()) {
                // 已结束（完成/出错/取消）或已跳过：不再发起分析，避免把终态改回"扫描中"
                if (result.isSkipRequested()) finishSkipped(result);
                return;
            }
            notifyResultUpdated(result);

            // 入队后被用户跳过：不再发起 LLM 调用
            if (result.isSkipRequested()) {
                finishSkipped(result);
                return;
            }

            // 调用 AI 分析（支持流式输出）：批次结果走序列级分析，单请求走单请求分析
            // 增量文本始终带 result id，UI 侧按 id 归位，不依赖任何「当前流式结果」共享状态
            final int resultId = result.getId();
            Consumer<String> streamHandler = chunk -> {
                if (result.isSkipRequested()) {
                    // 扫描途中被跳过：停止向该行追加流式内容
                    return;
                }
                if (onStreamingChunk != null) {
                    try {
                        onStreamingChunk.accept(resultId, chunk);
                    } catch (Exception e) {
                        logError("流式输出回调异常: " + e.getMessage());
                    }
                }
            };
            String aiResponse = result.isBatch()
                ? apiClient.analyzeBatch(result.getBatchRequests(), cancelFlag, streamHandler, result.getProject())
                : apiClient.analyzeRequest(result.getRequestResponse(), cancelFlag, streamHandler, result.getProject());

            // 检查是否已取消
            if (cancelFlag.get()) {
                result.markCancelled();
            } else {
                // 标记完成（会自动解析风险等级；跳过途中返回的结果不会覆盖 SKIPPED）
                result.markCompleted(aiResponse);
                if (!result.isSkipRequested()
                        && result.getStatus() == ScanResult.ScanStatus.COMPLETED) {
                    // fact 锚定（ARTEX 语义）：完成的扫描在接口上落一条 ANALYSIS_FACT，
                    // 覆盖图据此把接口标记为“已分析”
                    recordAnalysisFacts(result);
                }
            }

        } catch (Exception e) {
            if (cancelFlag.get()) {
                result.markCancelled();
            } else {
                result.markError(e.getMessage());
                logError("扫描请求失败: " + result.getShortUrl() + " - " + e.getMessage()
                        + "\n" + com.ai.analyzer.util.AppLogBuffer.describeChain(e, 6));
            }
        }

        // 更新计数和通知（跳过与消费者并发时只计一次）
        int completed;
        if (result.markCompletionCounted()) {
            completed = completedCount.incrementAndGet();
        } else {
            completed = completedCount.get();
        }
        notifyResultUpdated(result);
        if (!result.isSkipRequested()) {
            notifyHighRiskIfApplicable(result);
        }
        updateStatus();

        // 通知进度
        int total = totalCount.get();
        if (total > 0) {
            notifyProgressChanged(completed * 100 / total);
        }
    }

    /** 把完成的扫描写入图谱的 fact 锚点（每个被分析请求一条 COVERS 边）。 */
    private void recordAnalysisFacts(ScanResult result) {
        List<HttpRequestResponse> requests;
        try {
            requests = result.isBatch() ? result.getBatchRequests()
                    : java.util.Collections.singletonList(result.getRequestResponse());
        } catch (Exception e) {
            return;
        }
        if (requests == null) return;
        com.ai.analyzer.project.ProjectContext ctx = result.getProject();
        if (ctx == null || ctx.isClosed()) return; // 项目已删除：结论不落到任何其他项目
        // 唯一 sid：结果 id 在清空/重启后会从 1 重新分配，只用 id 会把新结论并进旧节点
        String run = java.util.UUID.randomUUID().toString().substring(0, 8);
        int index = 0;
        for (HttpRequestResponse rr : requests) {
            try {
                if (rr != null && rr.request() != null) {
                    ctx.graph().recordAnalysisFact(
                            rr.request().method(), rr.request().url(),
                            "scan #" + result.getId(), "scan-" + run + "-" + result.getId() + "-" + index);
                }
            } catch (Exception ignored) {
                // 图谱写入失败不影响扫描结果
            }
            index++;
        }
    }

    private void finishSkipped(ScanResult result) {        int completed;
        if (result.markCompletionCounted()) {
            completed = completedCount.incrementAndGet();
        } else {
            completed = completedCount.get();
        }
        notifyResultUpdated(result);
        updateStatus();
        int total = totalCount.get();
        if (total > 0) {
            notifyProgressChanged(completed * 100 / total);
        }
    }

    /**
     * 跳过某个结果的扫描（被动扫描 Tab 的「跳过扫描」按钮）。
     *
     * <p>等待中的结果会从队列移除，不再发起 LLM 调用；扫描中的结果会置位跳过标记，
     * 停止向界面追加流式内容，并在本轮调用结束时保留「已跳过」状态（已发生的调用无法撤回）。
     *
     * @return true 表示本次操作生效
     */
    public boolean skipResult(int id) {
        ScanResult result = getResultById(id);
        if (result == null) return false;
        ScanResult.ScanStatus status = result.getStatus();
        if (status == ScanResult.ScanStatus.COMPLETED
                || status == ScanResult.ScanStatus.ERROR
                || status == ScanResult.ScanStatus.CANCELLED
                || status == ScanResult.ScanStatus.SKIPPED) {
            return false;
        }
        boolean removed = scanQueue.remove(result);
        if (removed) {
            queuedCount.updateAndGet(v -> v > 0 ? v - 1 : 0);
        }
        result.requestSkip("用户手动跳过");
        if (status == ScanResult.ScanStatus.PENDING) {
            // 不会再有消费者处理它，由这里完成计数；若恰好有直接扫描线程，
            // markCompletionCounted 保证不会重复计数
            if (result.markCompletionCounted()) {
                completedCount.incrementAndGet();
            }
            notifyResultUpdated(result);
            updateStatus();
        } else {
            notifyResultUpdated(result);
        }
        logInfo("已跳过扫描: " + result.getShortUrl());
        return true;
    }
    
    /**
     * 更新状态显示
     */
    private void updateStatus() {
        int queued = queuedCount.get();
        int completed = completedCount.get();
        int total = totalCount.get();
        
        String status = String.format("被动扫描中 - 队列: %d, 已完成: %d/%d", queued, completed, total);
        notifyStatusChanged(status);
    }
    
    /**
     * 标记所有等待中的任务为取消
     */
    private void markPendingAsCancelled() {
        synchronized (scanResults) {
            for (ScanResult result : scanResults) {
                if (result.getStatus() == ScanResult.ScanStatus.PENDING ||
                    result.getStatus() == ScanResult.ScanStatus.SCANNING) {
                    result.markCancelled();
                    notifyResultUpdated(result);
                }
            }
        }
    }
    
    // ========== 手动添加请求 ==========
    
    /**
     * 手动添加单个请求到扫描队列
     */
    /**
     * 手动添加单个请求并立即异步分析（右键「发送到AI分析」入口）。
     * 即使被动扫描未启动也能独立分析，结果通过 onResultUpdated 回调通知 UI。
     */
    public void analyzeSingleRequest(HttpRequestResponse requestResponse) {
        analyzeAddedRequest(addRequest(requestResponse));
    }

    /**
     * 启动一个已经通过 {@link #addRequest} 加入列表的请求。
     *
     * <p>不能在这里再次调用 addRequest：调用方已经加过一次，去重键命中会返回 null，
     * 导致「被动扫描停止时手动发送到 AI 分析」永远不启动（行一直停在“分析中...”）。
     */
    public void analyzeAddedRequest(ScanResult result) {
        if (result == null) return;
        // 被动扫描运行中时 addRequest 已入队，交给队列消费者处理，避免重复分析
        if (isRunning.get()) return;
        if (result.getStatus() != ScanResult.ScanStatus.PENDING) return;
        new Thread(() -> scanRequest(result), "pscan-direct-" + result.getId()).start();
    }

    public ScanResult addRequest(HttpRequestResponse requestResponse) {
        ScanResult result = new ScanResult(nextId.getAndIncrement(), requestResponse);
        com.ai.analyzer.project.ProjectContext ctx = currentProject();
        result.setProject(ctx);
        String dedupeKey = scoped(ctx, result.getDeduplicationKey());
        
        if (scannedKeys.contains(dedupeKey)) {
            logInfo("请求已存在，跳过: " + result.getShortUrl());
            return null;
        }
        
        scannedKeys.add(dedupeKey);
        scanResults.add(result);
        totalCount.incrementAndGet();
        result.setPriority(computePriority(result));
        
        if (!isRunning.get()) {
            // 右键「发送到AI分析」在扫描未启动时自动启动：该请求是本轮分析的明确目标，
            // 静默入表只会让用户以为已分析
            try {
                logInfo("扫描未运行，为直接发送的请求自动启动被动扫描");
                startPassiveScan();
            } catch (Exception e) {
                logError("自动启动被动扫描失败: " + e.getMessage());
            }
        }
        if (isRunning.get()) {
            boolean dropped = false;
            synchronized (scanQueue) {
                if (scanQueue.size() >= QUEUE_CAPACITY) {
                    dropped = true;
                } else {
                    scanQueue.offer(result);
                    queuedCount.incrementAndGet();
                }
            }
            if (dropped) {
                result.markError("队列已满");
                releaseKeys(result);
                completedCount.incrementAndGet();
                notifyResultUpdated(result);
            } else if (onNewRequestQueued != null) {
                onNewRequestQueued.accept(result);
            }
        } else {
            // 启动失败（如 API 未配置）：标记错误而不是无声等待
            result.markError("扫描未能启动，请检查 API 配置");
            completedCount.incrementAndGet();
            notifyResultUpdated(result);
        }
        updateStatus();
        return result;
    }
    
    /**
     * 按请求特征打分，决定处理优先级（越大越先处理）。
     * 评分不依赖 PreScan（PreScan 保持可选）：POST/PUT/PATCH +2，带 query +1，带会话 +1，新端点 +2。
     */
    private int computePriority(ScanResult result) {
        try {
            HttpRequestResponse rr = result.getRequestResponse();
            if (rr == null || rr.request() == null) return 0;
            burp.api.montoya.http.message.requests.HttpRequest req = rr.request();

            int priority = 0;
            String method = req.method() != null ? req.method().toUpperCase(java.util.Locale.ROOT) : "";
            if ("POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method)) {
                priority += 2;
            }
            String url = req.url();
            if (url != null && url.contains("?")) {
                priority += 1;
            }
            String sessionKey = RequestFingerprint.sessionKey(rr);
            if (sessionKey != null && !sessionKey.endsWith("|anon")) {
                priority += 1;
            }
            String endpoint = scoped(result.getProject(), endpointKey(req));
            if (endpoint != null && seenEndpoints.add(endpoint)) {
                priority += 2; // 新端点优先
            }
            return priority;
        } catch (Exception ignored) {
            return 0;
        }
    }

    private static String endpointKey(burp.api.montoya.http.message.requests.HttpRequest req) {
        try {
            String method = req.method() != null ? req.method().toUpperCase(java.util.Locale.ROOT) : "";
            String url = req.url();
            if (url == null) return null;
            int q = url.indexOf('?');
            return method + "|" + (q >= 0 ? url.substring(0, q) : url);
        } catch (Exception ignored) {
            return null;
        }
    }

    // ========== 主动审计结果合并 ==========

    /**
     * 把 Burp 主动审计发现的问题作为已完成结果直接并入结果列表（不再入队 AI 分析）。
     * 与被动结果共用同一列表与去重键，UI 无需额外处理。
     */
    public ScanResult addAuditIssue(burp.api.montoya.scanner.audit.issues.AuditIssue issue) {
        if (issue == null) {
            return null;
        }
        ScanResult result = ScanResult.fromAuditIssue(nextId.getAndIncrement(), issue);
        com.ai.analyzer.project.ProjectContext ctx = currentProject();
        result.setProject(ctx);
        String dedupeKey = scoped(ctx, result.getDeduplicationKey());
        if (scannedKeys.contains(dedupeKey)) {
            logInfo("主动审计问题已存在，跳过: " + result.getShortUrl());
            return null;
        }
        scannedKeys.add(dedupeKey);
        scanResults.add(result);
        completedCount.incrementAndGet();
        totalCount.incrementAndGet();
        notifyResultUpdated(result);
        updateStatus();
        return result;
    }

    // ========== 清空和重置 ==========
    
    /**
     * 清空扫描结果
     */
    /**
     * 删除单条结果（UI「删除选中」）。同时释放去重键与计数，
     * 否则该请求无法再次加入、统计信息与表格不一致。
     */
    public void removeResult(int id) {
        ScanResult removed = null;
        synchronized (scanResults) {
            for (ScanResult r : scanResults) {
                if (r.getId() == id) {
                    removed = r;
                    break;
                }
            }
            if (removed != null) {
                scanResults.remove(removed);
            }
        }
        if (removed == null) return;
        releaseKeys(removed);
        totalCount.updateAndGet(v -> v > 0 ? v - 1 : 0);
        boolean finalized = removed.getAnalysisResult() != null
                || removed.getErrorMessage() != null
                || (removed.getStatus() != ScanResult.ScanStatus.PENDING
                    && removed.getStatus() != ScanResult.ScanStatus.SCANNING);
        if (finalized) {
            completedCount.updateAndGet(v -> v > 0 ? v - 1 : 0);
        }
        updateStatus();
    }

    /** 只清某个项目的结果（扫描不停止，其余项目的结果保留）。 */
    public void clearResults(com.ai.analyzer.project.ProjectContext project) {
        List<ScanResult> removed = new ArrayList<>();
        synchronized (scanResults) {
            scanResults.removeIf(r -> {
                if (r.getProject() != project) return false;
                removed.add(r);
                return true;
            });
        }
        for (ScanResult r : removed) {
            if (scanQueue.remove(r)) {
                queuedCount.updateAndGet(v -> v > 0 ? v - 1 : 0);
            }
            boolean counted = !r.markCompletionCounted(); // 已计过完成的要扣回；未计的这里占位，消费者不会再计
            r.requestSkip("项目结果已清空");
            releaseKeys(r);
            totalCount.updateAndGet(v -> v > 0 ? v - 1 : 0);
            if (counted) completedCount.updateAndGet(v -> v > 0 ? v - 1 : 0);
        }
        if (project != null) {
            String prefix = projectKey(project) + "|";
            synchronized (seenEndpoints) {
                seenEndpoints.removeIf(k -> k.startsWith(prefix));
            }
        }
        // ID 不回收：迟到的回调仍带着旧 ID
        updateStatus();
    }

    /** 某个项目的结果（按项目实例匹配）。 */
    public List<ScanResult> getScanResults(com.ai.analyzer.project.ProjectContext project) {
        synchronized (scanResults) {
            return scanResults.stream().filter(r -> r.getProject() == project).toList();
        }
    }

    public void clearResults() {
        if (isRunning.get()) {
            stopPassiveScan();
        }
        
        scanResults.clear();
        scannedKeys.clear();
        seenEndpoints.clear();
        scanQueue.clear();
        completedCount.set(0);
        totalCount.set(0);
        queuedCount.set(0);
        // nextId 不归零：迟到的回调与流式缓冲仍带着旧 id，复用会串到新结果上
        rateLimitedCount.set(0);
        hostRateLimiter.reset();
        batchCollector.clear();
        
        notifyStatusChanged("已清空");
        logInfo("扫描结果已清空");
    }
    
    // ========== 状态查询 ==========
    
    public boolean isRunning() {
        return isRunning.get();
    }
    
    public int getCompletedCount() {
        return completedCount.get();
    }
    
    public int getTotalCount() {
        return totalCount.get();
    }
    
    public int getQueuedCount() {
        return queuedCount.get();
    }
    
    public int getProgress() {
        int total = totalCount.get();
        if (total == 0) return 0;
        return completedCount.get() * 100 / total;
    }
    
    public List<ScanResult> getScanResults() {
        return new ArrayList<>(scanResults);
    }
    
    public ScanResult getResultById(int id) {
        synchronized (scanResults) {
            for (ScanResult result : scanResults) {
                if (result.getId() == id) {
                    return result;
                }
            }
        }
        return null;
    }
    
    public Map<ScanResult.RiskLevel, Integer> getStatsByRiskLevel() {
        Map<ScanResult.RiskLevel, Integer> stats = new EnumMap<>(ScanResult.RiskLevel.class);
        for (ScanResult.RiskLevel level : ScanResult.RiskLevel.values()) {
            stats.put(level, 0);
        }
        
        synchronized (scanResults) {
            for (ScanResult result : scanResults) {
                if (result.getStatus() == ScanResult.ScanStatus.COMPLETED) {
                    ScanResult.RiskLevel level = result.getRiskLevel();
                    stats.put(level, stats.get(level) + 1);
                }
            }
        }
        
        return stats;
    }
    
    // ========== 回调通知 ==========
    
    private void notifyResultUpdated(ScanResult result) {
        if (onResultUpdated != null) {
            try {
                onResultUpdated.accept(result);
            } catch (Exception e) {
                logError("结果更新回调异常: " + e.getMessage());
            }
        }
    }

    /**
     * 高危（HIGH/CRITICAL）且已完成的结果触发协作回调（被动 → 主动审计队列）。
     * 批次结果（isBatch）不触发，仅针对单请求分析。
     */
    private void notifyHighRiskIfApplicable(ScanResult result) {
        if (onHighRiskResult == null || result == null) {
            return;
        }
        if (result.getStatus() != ScanResult.ScanStatus.COMPLETED || result.isBatch()) {
            return;
        }
        ScanResult.RiskLevel level = result.getRiskLevel();
        if (level != ScanResult.RiskLevel.HIGH && level != ScanResult.RiskLevel.CRITICAL) {
            return;
        }
        if (result.getRequestResponse() == null) {
            return;
        }
        try {
            onHighRiskResult.accept(result);
        } catch (Exception e) {
            logError("高危结果回调异常: " + e.getMessage());
        }
    }
    
    private void notifyStatusChanged(String status) {
        if (onStatusChanged != null) {
            try {
                onStatusChanged.accept(status);
            } catch (Exception e) {
                logError("状态变化回调异常: " + e.getMessage());
            }
        }
    }
    
    private void notifyProgressChanged(int progress) {
        if (onProgressChanged != null) {
            try {
                onProgressChanged.accept(progress);
            } catch (Exception e) {
                logError("进度变化回调异常: " + e.getMessage());
            }
        }
    }
    
    // ========== 日志 ==========
    
    private void logInfo(String message) {
        if (api != null) {
            api.logging().logToOutput("[PassiveScanManager] " + message);
        }
    }
    
    private void logError(String message) {
        if (api != null) {
            api.logging().logToError("[PassiveScanManager] " + message);
        }
    }
}
