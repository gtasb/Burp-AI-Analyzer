# 链路梳理与 Code Review（2026-11-26）

基于远端最新 main 重做。分三部分：主链路、按项目管理的设计、审查发现（已修 / 未修）。

## 1. 主链路

```
Burp 加载 → AIExtension.initialize
  ├─ AIAnalyzerTab（主面板）
  │    ├─ ProjectBar（顶部项目切换） / 「项目」页 ProjectManagePanel
  │    ├─ 请求分析：ActiveAnalysisPanel ──► ACTIVE AgentApiClient ──► AgentScopeAgentRuntime(HarnessAgent)
  │    │        └─ 每轮结束 CompletedRun(project, sid) ──► OrganizerCoordinator ──► ORGANIZER AgentApiClient
  │    │                  ├─ graph_record_analysis_fact（覆盖锚点） / 报告 → <项目>/reports
  │    │                  └─ continueWithInstruction → ACTIVE 下一轮（Loop 模式）
  │    ├─ 被动扫描：HttpHandler → PassiveScanManager.enqueueRequest
  │    │        ├─ 捕获当前 ProjectContext → 范围过滤 → ctx.graph().observe（资产入图）
  │    │        ├─ L0 静态过滤 / 去重（键带项目）/ SessionBatchCollector（批次键带项目）
  │    │        └─ PassiveScanApiClient（每项目一个 ReActAgentRuntime）→ RiskLevelParser → ScanResult
  │    ├─ 资产图谱：GraphViewerPanel(ProjectManager) → 当前项目 GraphStore
  │    └─ 配置：SettingsPanel → AgentConnectionConfig 快照分发到 4 个客户端，后台 warmup
  └─ 侧栏：ChatPanel ──► SIDEBAR AgentApiClient（长期记忆；聊天记录按项目）
```

跨 agent 只传单向摘要（AgentDigestStore → ACTIVE 提示词），不传原始消息。

## 2. 按项目管理

| 概念 | 位置 |
|---|---|
| 默认项目数据目录 | 工作区根（升级零搬迁） |
| 其他项目 | `<工作区>/projects/<id>/`，元数据 `project.json`、`state.json`（各角色上次 sid） |
| 当前项目 | `projects/last-project.json`；Burp 项目文件 `extensionData` 存 `ai-analyzer.projectId` |
| 删除 | 移入 `projects/.trash/`，不能删默认项目或当前项目 |
| 项目内资源 | `GraphStore`、`SessionStore`、`AgentDigestStore`、cache/artifacts/reports、聊天记录 |
| AgentScope 会话状态 | 非默认项目 `<项目>/.agent-state/<agentName>`；默认项目沿用 `~/.agentscope/state` |

规则：
- 任务开始时取一次 `ProjectContext` 并一直使用；切换不关闭旧 context，迟到写入落回原项目；删除后 context 关闭，写入丢弃。
- 切换流程串行（单线程执行器）：停主动/整理/侧栏 → 限时等待（8s）→ `switchTo` → 三个客户端 `bindProject` → EDT 刷新主动面板与被动表。被动扫描不停。
- 设了目标范围的项目：范围外流量不入图、不扫描；系统提示词禁止主动请求范围外目标。
- 被动结果、去重键、批次键以项目实例（数据目录）区分，而不是 id（不同工作区根的默认项目都叫 `default`）。

## 3. 审查发现

### 已修复（均有回归测试）

**项目/会话隔离**
- 运行开始后在工作线程重读项目 → 可能写错项目：`analyzeRequestStream(..., expectedEpoch, expectedSessionId)` 不一致则放弃。
- 切项目时迟到的整理轮/续跑指令落进新项目时间线：按运行开始时的世代与项目 epoch 校验，过期丢弃。
- 切项目清空了全局的主动/被动提示词。
- 清理 Agent 记忆后会话 id 变了但主动面板未同步（`syncSessionFromClient`）。
- 不同工作区根的默认项目共用被动去重键与结果；「清空」后计数错乱、批次去重键泄漏。
- 工作区路径逐键生效，半截路径会换库并销毁运行时；改为回车/失焦。
- 8.3 短路径转换用 UTF-8 解码 GBK 输出，中文+空格路径被改坏（已删除）。
- 启动时在设置加载前就创建回落工作区目录。

**被动扫描**
- 已完成结果被消费者 `markScanning` 拉回扫描中（偶发失败用例的根因）；终态不可回退。
- 目标响应里照抄的 `FINAL_RISK: NONE` 盖过真实高危：只认末尾结论行，且其后说明不能带不同等级。
- 低价值标记被 Markdown/think 包裹时识别失败；报告中引用标记被误判为跳过。
- 空输入/预算耗尽/非法输入返回「风险等级: 无」被当成安全结论；改为抛错。

**图谱**（graph 修复 agent）
- 释放文件与写入竞态、multipart 参数、CONFIRMED 被降级、REJECTED 边与邻居索引、指纹版本、root 归一化、证据无限增长、修复 SQL 顺序、假设节点产生幽灵接口、instruction 注释注入等 12 项（详见对应测试）。

**其他**
- MCP 地址/命令行里的凭据写入落盘日志：`AgentScopeMcpManager.redact`。
- ChatPanel 把工具参数和思考文本打到 Burp Output；聊天记录反序列化无白名单（已加 ObjectInputFilter）。
- `JsonParser` 遇到 `[}]` 一类输入不前进而死循环。
- 拉模型列表自动跟随重定向会把 API Key 带到其他主机；改为只跟随同源。
- 运行时取消可能挂起（takeUntilOther + closed 标志）。
- CI：推 `v*` tag 不触发发布；`inputs.release` 直接拼进脚本（注入）。
- 测试把 `user.home` 指向真实目录，污染真实数据：surefire argLine 写死隔离目录。

### 未修复（建议后续处理）

| 问题 | 影响 |
|---|---|
| `fetch_url` SSRF 过滤仍可被十进制/八进制 IP、DNS 重绑定绕过 | 中 |
| `ShellExecTool` 超时只杀直接子进程，孙进程残留 | 中 |
| PreScan 规则若干正则存在 ReDoS 风险 | 中 |
| stdio MCP 共享连接键未包含 args | 低 |
| 批次被截断时仍对全部接口写 COVERS | 低 |
| `addAuditIssue` 未去重 | 低 |
| 被动扫描继承 CLI/MCP 工具（攻击面大于必要） | 低 |
| 默认项目聊天记录在不同工作区根之间共用 | 低 |
| `ProjectManager.delete` 在锁内、EDT 上关闭资源 | 低 |
| 设置 save/load 字段对称性未全量审计 | — |
| 图谱侧栏只能写 kind=note，人类无法创建 instruction 笔记（agent 写 instruction 现已被拒绝，提示词仍让 agent 先读人类指令） | 低，需加 UI |
| 旧笔记导入的内容（notebook-import）现在按非人工/不可信处理 | 说明 |

验证：`mvn -B -ntp clean package` 680 个测试全部通过；真实 Burp 环境的 P0 UI 实测（burp-ui-test attach agent）本机不存在，未执行，改用离屏 JFrame 冒烟（真实 AIExtension + mock Montoya，路径含中文与空格）全部通过。
