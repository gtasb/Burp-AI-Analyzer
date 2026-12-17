# AGENTS.md

## P0 测试规则（永久生效，不可跳过）

**任何 UI 相关改动，开发 agent 必须实际操作 Burp UI 进行端到端测试，不可仅靠单元测试交付。**

- 测试基础设施：`%LOCALAPPDATA%/Temp/burp-ui-test/` 下的 attach agent
  （UITestAgent）+ Python drive.py。通过 `jcmd <pid> JVMTI.agent_load` 注入 Burp JVM，
  在 EDT 上驱动 Swing 组件（find/click/type/dump/eval/screenshot/tabs/combo/checkbox）。
- 测试流程：编译打包 → 等自动重载（或 one-shot agent 调 MontoyaApi 重载）→
  drive.py 发命令操作 UI → dump 组件树断言 → 截屏留证。
- 一次性反射操作（clearResults/analyzeDirectRequest 等）用 OneShot*.java agent，
  通过 MontoyaApi **接口**（非实现类，实现类被混淆）调用。
- 每次 UI 改动后至少跑：流式输出可见性、工具行显示、新会话/停止/清空、
  Loop→organizer 链路、端到端带工具调用的分析。
- 单元测试（mvn test）是必要但不充分条件；UI 实测是充分条件。
- **测试绝不能碰真实用户数据**：代码会读写 `~/.burp_ai_analyzer_settings`、`~/.agentscope/state`、
  `~/ai-analyzer-logs` 以及设置里指向的真实工作区。pom 的 surefire `argLine` 已把 `user.home` 与
  `agentscope.state.home` 指到 `target/test-home`；用 `-DargLine=...` 覆盖不会生效（argLine 是写死的）。
  自己写的探针/冒烟程序同样必须带 `-Duser.home=<临时目录> -Dagentscope.state.home=<临时目录>`。
- 探针日志：`~/ai-analyzer-logs/plugin-YYYYMMDD.log`（磁盘镜像，可直接读）。

## Build & test

```powershell
mvn clean package           # full build + tests
mvn test                    # 634 tests, ~3 min（surefire 把 user.home 指到 target/test-home）
```

Requires JDK 21 + `--enable-preview` (Maven config handles this).

## Architecture

- **Entrypoint**: `src/com/ai/analyzer/core/AIExtension.java` — `implements BurpExtension`
- **Agent runtime**: `AgentScopeAgentRuntime` wraps AgentScope 2.0 `HarnessAgent` via `streamEvents()`
- **Two parallel clients**: `AgentApiClient` (active/chat) and `PassiveScanApiClient` (batch). They have ~90% duplicated code — editing one likely needs the same change in the other
- **UI**: `AIAnalyzerTab` (3475 lines) is the main JPanel tab; `ChatPanel` is the side panel
  (since 2026-12-11 it renders through the same `ui/active/ChatTimeline` cards as the active panel:
  user/assistant cards, inline tool rows, thinking line; no separate debug pane)

## Key dependencies

`io.agentscope:agentscope-harness:2.0.5` (via `${agentscope.version}`, the latest stable; 2.1.0
still BETA) — HarnessAgent provides native tools:
- `execute` (native shell tool; the actual `ShellExecuteTool.NAME` constant is `execute`, **not** `execute_shell_command` — controlled by `enableCliTool` checkbox)
- `agent_spawn`/`agent_send`/`agent_list` (sub-agents, always enabled)
- `read_file`/`write_file`/`edit_file`/`grep`/`glob` (filesystem, controlled by `enableFileSystemAccess`)
- Tool results >16KB auto-evicted to disk, readable via `read_file`

## Sandbox vs permission mode (two independent layers)

- **File sandbox** (`LocalFilesystemSpec.mode`, set in `AgentScopeAgentRuntime`): constrains which
  **paths** file tools may touch. `UNRESTRICTED` (default, sandbox off) = any path;
  `ROOTED` = workspace/project roots only. Toggled by `enableFileSystemSandbox` in the CLI tab.
- **Permission mode** (`PermissionContextState.mode`, hardcoded `BYPASS`): constrains whether a tool
  call is **allowed to execute at all**, for every tool. AgentScope offers 5 (`DEFAULT`,
  `ACCEPT_EDITS`, `EXPLORE`, `BYPASS`, `DONT_ASK`) but only non-interactive ones would be safe here:
  the confirm handler is auto-approve (`-> true`), so `DEFAULT`/`ACCEPT_EDITS` would ask-then-auto-yes
  and risk re-triggering the historical ASKING stall. Do not add a UI for them without a real dialog.

## Shell environment

`ShellEnvironment.augmentedEnv()` must be passed to every child process. Burp's own process PATH is
sometimes truncated to just its bundled JRE (launchers/shortcuts/services), which makes `python`,
`py`, `where`, `curl` all disappear. Two separate paths need it: the Harness spec
(`.inheritEnv(true).env("PATH", ...)`) and our own `ShellExecTool` (passive scan).

## File-tool path resolution (namespace)

Relative paths passed to file tools get a **namespace prefix** (`user.name`) injected by
`LocalFilesystem.applyNamespacePrefix`, so they land in `<workspace>\<user.name>\...`. Harness's
`LocalFilesystemSpec.project` is set to that same directory so the shell's default cwd matches
(`resolveFileToolRoot`). Without this alignment the agent writes a file and then cannot find it from
`execute`. Absolute paths are NOT namespaced.

## Knowledge graph (assets / fingerprints / inference / notes)

- Node types: `ORIGIN, INTERFACE, PARAMETER, MODULE, TECHNOLOGY, VERSION` plus `RESOURCE`
  (JS/CSS/source map), `EVIDENCE`, `FEATURE`, `BACKEND_HYPOTHESIS`, `VULN_CLASS`, `CANDIDATE`,
  `ANALYSIS_FACT`, `NOTE`. Fingerprints are first-class `TECHNOLOGY` nodes (property `category` =
  frontend/backend/server/middleware/library) with `EVIDENCE --INDICATES--> TECHNOLOGY`.
- **Notebook was merged into the graph** (the `.md` subsystem is gone). Notes are `NOTE` nodes:
  `canonical_key = root|note:<uuid>`, properties `{content, kind, version, author, target, edited_at}`,
  attached with `NOTE --RELATED_TO--> node` (site-level notes hang off ORIGIN). Version is per-root,
  allocated inside `GraphDatabase.upsertNote` (single synchronized call) and used for incremental
  `graph_get_notes(root, since_version)`. Notes are excluded from `listNodes`/`listEdges`, so they
  never consume the viewer's 500-node budget and are never drawn on the canvas.
- One-time migration: `graph/LegacyNotebookImporter` imports `<workspace>/notebooks/*.md` into NOTE
  nodes on first open of a workspace, then deletes the files. Import failures keep the original files.
- Node assessment: `graph_assess_node(node_id, priority, assessment, next_step)` writes
  `assess_priority|assess_summary|assess_next_step|assess_by|assess_at` into the node's properties.
  `low`/`none` mean a confirmed dead end. The viewer sidebar renders this as “Agent 判断”.
- `PassiveScanManager.enqueueRequest` calls `GraphStore.observe` **before** the L0 static filter,
  so JS/CSS/source maps are recorded as `RESOURCE` (never sent to the LLM) and JS API paths add
  `RESOURCE --CALLS--> INTERFACE` edges when the interface already exists.
- Agent write tools: `graph_upsert_fingerprint`, `graph_add_feature` (optional `vuln_class` →
  `FEATURE --SUGGESTS--> VULN_CLASS`), `graph_add_backend_hypothesis` (evidence → `SUPPORTS`),
  `graph_add_note`, `graph_get_notes`, `graph_assess_node`. Both system prompts instruct agents to
  read human `instruction` notes first and to assess nodes after analysis.
- `graph_upsert_observation` for `INTERFACE` accepts `name` = full URL, or `name` = `METHOD /path`
  with `root` = Origin, or (legacy) a full URL in `root`. Do **not** parse `root` as the request URL
  when it is just an Origin — that historical bug always produced `GET /`. `NOTE` is rejected there;
  notes must go through `graph_add_note`.
- Coverage follows ARTEX's fact-anchor semantics: a completed passive scan writes an
  `ANALYSIS_FACT` node plus `COVERS --> INTERFACE`; the viewer paints only COVERS-anchored assets
  as “已分析”. Skipped/low-value scans do not anchor. Active/chat analysis also anchors after a
  normal (non-cancelled, non-throwing) completion (recorded by the passive/organizer sides; the
  active agent itself no longer auto-anchors, the organizer's `graph_record_analysis_fact` covers it).
  Human-added nodes default to `INFERRED`; ticking “我已验证” creates them as `CONFIRMED`.
- Viewer (`ui/GraphViewerPanel` + `ui/GraphSidebarPanel` + `ui/GraphNodeDialog`): horizontal split
  (canvas | resizable sidebar), sidebar has node detail (assessment, neighbor counts, parameters)
  over an editable notes list. ARTEX-like force parameters, folds by parent+type (PARAMETER 0,
  EVIDENCE 2, RESOURCE 6, others 12; click “…” to expand), and exports a self-contained HTML.
  **Containment direction is edge-specific**: `HAS_*`/`LOADS`/`USES_*`/`EXPOSES`/`RESOLVES_TO`/`HOSTS`
  are parent→child; `BELONGS_TO`/`INDICATES`/`SUPPORTS`/`SUGGESTS`/`DERIVED_FROM`/`CALLS` are
  child→parent. Treating every source as a child inverted the tree and made the graph collapse.
  The layout also runs a separation pass and auto-zooms (√n, cap 4×) for large graphs; “重新布局”
  resets pan/zoom.
- Custom MCP config (`agent/mcpclient/CustomMcpConfigParser`) accepts a JSON array **or a single
  object**, and both `authorization` (string) and `headers`/`header` (object). `AgentScopeMcpManager.headersOf`
  merges them (auto `Bearer `); registration, `testConnection` and the shared-client key all use it.


## Multi-agent architecture (active / sidebar / organizer)

Three independent `AgentApiClient` instances, each with its own runtime, session id, single-flight
lock and consumers:

- **SIDEBAR** (`AIAnalyzerTab.sidebarApiClient`, returned by `getApiClient()`): Burp side panels;
  behavior unchanged; owns long-term memory (shared workspace, `MemoryConfig` hooks enabled).
- **ACTIVE** (`AIAnalyzerTab.apiClient`): request-analysis tab. Registers the full `GraphTool`
  (read+write, user decision 2026-11-17: the active agent should record findings into the graph while
  testing; the organizer still merges/dedups at round end — canonical keys make double writes idempotent).
  `AgentApiClient.analyzeRequestStream` no longer calls
  `recordActiveAnalysisFact`; it records a `CompletedRun` handoff (method/url/prompt/response + `RunTranscript`, see “Loop handoff” below) and a
  run history entry instead. Memory hooks disabled; its transcript lives in `<workspace>/.agents/active`,
  but the model context itself is in the AgentScope state store (see “Projects” below).
- **ORGANIZER** (`AIAnalyzerTab.organizerClient`): independent context, state in
  `<workspace>/.agents/organizer`, memory disabled. Registers full `GraphTool` + `OrganizerTool`
  (`organizer_send_to_repeater`, `organizer_save_script`, `organizer_finish`) and a dedicated
  organizer system prompt. After each completed ACTIVE run, `OrganizerCoordinator` runs it to
  normalize evidence into the graph (`graph_record_analysis_fact` anchors coverage), inspect other
  agents' notes, and either continue the active agent with a concrete instruction or finish with a
  report saved under `<workspace>/reports/`. POCs are loaded into Repeater (never auto-sent);
  scripts go to `<workspace>/pocs/` and are never executed.

Cross-agent context is **one-way digests only**: sidebar's completed assistant text is recorded in
`AgentDigestStore` and prepended to ACTIVE prompts. Never inject raw messages/tool-call transcripts
between agents (tool pairing / DeepSeek reasoning would break).

Settings (`PluginSettings.organizerAutoContinue` default true, `organizerMaxRounds` default 0 =
unlimited) live in 配置 → 功能开关; `SettingsPanel` mirrors API config to sidebar + organizer via
`syncApiConfigToSidebar()`/`applyConfigTo()` and warms all three runtimes.

- **Active mode UI** (`ui/active/ActiveSessionWorkspace` + `ActiveAnalysisPanel` + `ChatTimeline`):
  session-style timeline with message cards (user / active analysis / organizer / report), inline tool
  rows and a throttled thinking line; assistant card title is just 「主动分析」（轮次只保留在状态栏
  「轮次：N」）. Header is ONE row（2026-12-15 用户要求合并，无折叠按钮）: target（「自由对话」占位）+
  targetDetail + Loop 模式勾选 + 计划模式下拉 + 阶段/轮次/token + 停止按钮；composer at the bottom. Left side is
  the collapsible multi-session sidebar (see "Session switcher & 多会话并行"). During a run, Enter (or
  the 插话 button) calls `AgentApiClient.interject`, forwarded to `AgentScopeAgentRuntime.interject` →
  AgentScope `HarnessAgent.interrupt(Msg)`; it does not start a new analysis.
  `getResultPane()`/`setActiveMode()` remain only for compatibility.

**Interjection semantics (probed against AgentScope 2.0.4, 2026-11; covered by `AgentInterjectTest`)**:
`interrupt(Msg)` without a slot key lands on `(__anon__, defaultSessionId)` and is silently dropped —
you must call `agent.interrupt(userId, sessionId, msg)` with the exact `slotKey(userId, sessionId)`
the run used. Even then the framework does NOT persist the message into session state: the turn ends
with `AgentResultEvent` whose `getGenerateReason() == GenerateReason.INTERRUPTED` (text
“I noticed that you have interrupted me…”), and the next request does not contain the message.
`AgentScopeAgentRuntime` therefore keeps a `pendingInterjections` queue: on the INTERRUPTED result it
emits a `RuntimeEventType.INTERRUPTED` event (consumers must treat the run as NOT completed — this is
what stops the organizer from firing after a stop/interject), then the chat loop re-enters
`buildEventStream` with the queued text as the next user message so the model actually reads it.
Before re-entering it emits `RuntimeEventType.RESUMED`, which tells consumers the INTERRUPTED was only
a round ending, not a run ending. `AgentApiClient` clears its sticky `interrupted` flag on RESUMED, so
a run that was interjected and then completed normally still counts as completed and triggers the
round-end organizer — without this, any interjection permanently disabled Loop auto-continue
(root-caused from a real 2026-12-01 log: interject at 13:42, resumed run finished at 13:47+, no
organizer ever ran). A cancelled/stopped run never emits RESUMED, so its run still ends as interrupted.
Timing caveat: an interject before the run registers (during agent build / first model call) is lost —
the UI disables the button until `isAnalyzing` is set, and `chatLocked` clears `pendingInterjections`
at the start of every new chat so a raced enqueue can never leak into a later turn.

**Session-context audit (2.0.5, covered by `MultiTurnContextAuditTest`)**: within one
`AgentScopeAgentRuntime`, turn N's model request must still contain turn 1's user text, the
assistant tool_calls, and the tool results — the full current-session context, not just the last
turn; different sessionIds are fully isolated (ACTIVE vs ORGANIZER never see each other's history);
every historical assistant message with `tool_calls` must carry `reasoning_content` (DeepSeek
protocol). ACTIVE/ORGANIZER additionally disable memory hooks and tools. **Correction (verified
2026-11-26 with javap/probes)**: session context is NOT in memory only — `HarnessAgent.Builder.build`
always creates a `JsonFileAgentStateStore`, `disableSessionPersistence()` does not affect it, and every
call reloads `<stateHome>/<agentName>/<user.name>/<sid>/agent_state.json`. Context survives runtime
rebuilds and restarts; whether a session can be resumed depends only on remembering its sid.

**Auto-loop guards (unlimited rounds must not blow up)**: `OrganizerCoordinator` refuses to continue
when the shared token budget is exhausted, when the instruction repeats, or when the reported gaps
repeat (no-progress); it no longer resets the organizer session (see “Loop handoff”); it keeps only the latest
pending `CompletedRun` when organizing is already in flight. `ActiveAnalysisPanel` clears
`lastCompletedRun` when a run starts so a cancelled/failed run can never re-trigger the organizer
with a stale handoff. Active UI shows 阶段/轮次/自动继续 plus a timeline that includes organizer tool
calls and decisions. **Missing-instruction fallback (2026-12-11)**: models sometimes call
`organizer_finish` with `continue_analysis=true` and only `gaps` (seen on two real machines). The old
`!instruction.isBlank()` guard then silently ended the loop with a report — the user just saw “整理完
不继续，等输入”. The coordinator now synthesizes the continuation instruction from `gaps` (prompt and
tool description also mark instruction as mandatory when continuing), and logs one structured
`决策 canContinue=…` line per decision so the next occurrence is diagnosable from `plugin-*.log`.

**Loop hardening (2026-12-15, 四路对抗审查修复)**：
- `pending` 交接改为 `PendingRun(run, gen)` 记录入队时的 `generation`，`resetLoop()` 清空 pending；
  旧轮即使从 worker 里被取出也会因代数过期被丢弃，不会误续跑到新循环。
- 整理轮的作用域白名单与交接文件改为挂在 `AgentApiClient` 上（`setOrganizerScope` /
  `setOrganizerHandoffFile`）：runtime 因设置变更重建时，新建的 `GraphTool`/`OrganizerTool` 自动恢复
  （旧实现只打到已 shutdown 的旧实例上，白名单和 handoff 静默失效）。
- `AgentApiClient` 记录 `streamInvalidated`：流式轮进行中 `invalidateAgentScopeRuntime()`（配置保存扇出）
  掐断 runtime 时，该轮按未完成处理（不生成 `CompletedRun`、不触发整理），不再把半截产出当正常收尾。
- `ActiveSessionWorkspace` 投递整理 sink 前在整理线程取 `currentRoundRun()` 随 runnable 带过线程边界
  （`panel.noteOrganizerRun`）：EDT 上 ThreadLocal 为 null 导致过期轮过滤/`lastOrganizerTag` 失效。
- 整理事件投递前再次校验 `isLive(gen) && isCurrent(run)`；`isRunning()`/`awaitIdle()` 计入 pending 交接。
- Loop 关闭时仍把完成轮交给整理（入图 + 报告），是否续跑由 coordinator 看 `autoContinueEnabled`；
  停止/清空复位阶段文案与整理状态；某面板改 Loop 勾选会同步其它打开的会话面板；`open` map 同步包装。
- `AgentScopeAgentRuntime.interject` 在 `interrupt` 抛异常时回滚刚入队的文本。

**Loop handoff & organizer context (2026-11-28)**:
- The handoff used to be only the active agent's final text truncated to 20k — every tool call, request,
  response and failed attempt was lost. `AgentApiClient` (ACTIVE) now records a `RunTranscript` from the
  runtime events (TEXT_DELTA / TOOL_START / TOOL_END with full args and output; the empty-args TOOL_START
  that precedes the full one is merged; TOOL_END pairs FIFO by tool name). `OrganizerCoordinator` writes
  the full transcript to `<project dataDir>/handoffs/<ts>-r<round>-<sid8>.md` (newest 300 kept) and puts a
  code-generated digest into the prompt: one line per tool call (never omitted; preview width scales with
  call count), compressed intermediate text, full conclusion segment. The organizer reads details with
  `organizer_read_handoff(start_line, max_lines, grep, file)` — only files in that handoffs dir, by bare
  name; long single-line outputs are shown as windows around the match.
- The every-10-rounds `startNewSession()` is gone. Organizer context length is left to Harness
  compaction with an organizer-specific `COMPACTION_SUMMARY_PROMPT` (sections: target/scope, confirmed,
  ruled out, open, graph writes, next step; must contain `{messages}`), wired via
  `AgentScopeAgentRuntime.Builder.compactionSummaryPrompt`. Cross-round hard state lives in a code-owned
  `LoopLedger` rendered into every prompt (last 8 rounds in full, older ones one line, >60 rounds only a
  count), so compaction can never lose which instructions were already issued. Covered by
  `OrganizerLoopContextTest`.

MCP connections are shared per endpoint with reference counting (`AgentScopeMcpManager.acquireSharedClient`/
`releaseSharedClient`), because each `HarnessAgent.close()` calls `Toolkit.closeMcpClients()` and
would otherwise kill the other agents' MCP connections. `AIExtension` unload calls
`closeAllSharedClients()`.

## Config distribution (snapshot pattern)

`core/AgentConnectionConfig` is an immutable record of everything the UI distributes to agent
clients（含 `thinkingEffort`）. `AgentApiClient.applySnapshot` and `PassiveScanApiClient.applySnapshot`
consume it through the existing diff-aware setters. All fan-out paths (`SettingsPanel.syncApiConfigToSidebar`,
`syncApiConfigToPassiveScan`, `AIAnalyzerTab.syncApiConfigToPassiveScan`) build the snapshot once
from `apiClient.getConfig()` and call `applySnapshot` — **never hand-copy setter lists again**;
the pre-refactor code had 4 hand-copied blocks / 71 setter calls and the audit found two drift
bugs in them. Adding a config field = add to the record + both `applySnapshot` implementations +
`from()`. UI→primary-client writes (`updateApiClientConfigForAnalysis`) stay explicit and then
fan out via snapshot.

## Tool-call visualization & Burp MCP send-tool blocklist

- Model-behavior message format is now `TYPE|字段…` (multi-field, `|` stripped from field
  content): `TOOL_START|工具名|参数摘要`, `TOOL_END|工具名|failed|true/false`. The old
  `TOOL_END|name|ok` single-detail format caused `✓ execute|ok` to display verbatim
  (the `|ok` suffix was never stripped — split() only cut the first `|`).
- Tool rows in ChatTimeline are pure-text (`调用中/完成/失败` + name + wrapped args + time),
  no ✓/▸ glyphs (missing glyphs render as boxes), START (with args) and END update the SAME row.
- `AgentScopeMcpManager.BURP_SEND_TOOLS` = {http_send_request, http_send_requests_parallel,
  http_race, http_send_request_chain, http_send_raw_bytes}. `ToolFilteringWrapper` removes them
  from listTools/getCachedTool at registration. Toggle `enableBurpMcpSendTools` (default false =
  blocked) in MCP 配置 tab; wired through PluginSettings/AgentConfig/AgentConnectionConfig and
  both clients (passive mirrors the active value). Rationale: these tools regularly hang 60s
  with no Reactor fallback; agents should prefer the command line (`execute` + curl) for sending
  requests — `curl_send_request` is the preferred channel, `execute` + curl the fallback
  (policy updated 2026-12-10: prompt now steers curl_send_request first — see "Tool dispatch" below).
- No interject button anymore (user 2026-11-17): Enter while analyzing = interject; the
  composer tooltip says so.
- `TokenUsageTracker.setListener` is now MULTI-listener (CopyOnWriteArrayList; `addListener`/
  `removeListener`; setListener delegates to addListener). It was single-consumer replace
  semantics — the active panel's listener silently evicted AIAnalyzerTab's (or vice versa),
  so one of the two token labels stayed 0 forever. Both register now.
- `OrganizerCoordinator.resetLoop` no longer pushes the "第 1 轮" phase (it fired BEFORE
  startAnalysisWorker and overwrote the panel's real round count in the phase line).
- Renames (user 2026-11-18, user-facing strings only; class/file/method names unchanged):
  「自动继续」→「Loop 模式」,「知识图谱」→「资产图谱」(tab title, settings, tooltips,
  system prompts, tool descriptions).

## Tool dispatch: environment prompt + call-guard middleware (2026-12-10)

用户反馈：模型在 Windows 上经常用 bash 语法（ls/cat/mkdir -p/export/python3/单引号）
调 `execute`；Burp MCP 调用超时/失败后原样重试；参数名写错（name vs technology、
root vs root_id、camelCase vs snake_case）导致整轮重来——浪费 token 与上下文。
分两层处理：

- **预防（提示词）**：`core/EnvironmentPrompt` 生成两段，由 `core/SystemPromptBuilder`
  （主动/侧栏/整理）与 `scan/pscan/SystemPromptBuilder`（被动）共同追加：
  - `# 执行环境`：OS + `execute` 的实际 shell（Windows = **cmd.exe**，不是 bash；
    由 harness `LocalFilesystemWithShell` 决定）、可用/不可用命令（dir/findstr/type vs
    ls/cat/grep）、编码事实（GBK 输出已解码；中文文件用 write_file）、失败先改写法别原样重复。
  - `# 工具选择与失败降级`：发请求优先级 curl_send_request > execute+curl >
    MCP http_send_*（默认屏蔽，调用报「工具不存在」）；失败硬性规则：同一调用最多重试
    2 次、MCP 超时立即换通道、MCP 不可用要明说。
  - `cliToolEnabled`/`mcpSendToolsEnabled`/`enableMcp` 参与提示词缓存哈希；默认基础提示词
   （Step 3 / Repeater 段）已从 http_send_request / create_repeater_tab 改为
   curl_send_request / repeater_send。
- **兜底（执行前修复）**：`agent/runtime/ToolCallGuardMiddleware`（Harness 侧注册在
  `HarnessAgent.Builder.middleware(...)`，被动侧注册在 `ReActAgentRuntime.buildAgent()`，
  均为 ReAct `onActing` 时机）调用 `ToolCallRepair`：
  工具名别名（bash/sh/execute_shell_command/run_command→execute）、参数名语义别名
  （`SEMANTIC_ALIASES`）与 camelCase↔snake_case 模糊匹配（按 `TOOL_PARAMS` 规范参数表，
  只在目标参数缺失时搬运、绝不覆盖）、`graph_upsert_fingerprint` 的
  name/type→technology/category、curl 的 headers 字符串→列表与 url 补协议/method 转大写、
  execute 的绝对路径 working_directory 丢弃、Windows 上 bash→cmd 保守翻译
  （mkdir -p/ls/cat/export/touch/python3；含管道或 2>&1 时不碰）。修复写 AppLogBuffer
  （ToolCallGuard 前缀）与 DebugContext；任何异常原样放行。
- Harness 原生 shell 工具的注册名是 **`execute`**（`ShellExecuteTool.NAME`）；
  `execute_shell_command` 是 core 里另一个未注册的类，日志/文档别再混用。
- 文件工具真实名字：`read_file` / `write_file` / `edit_file` / `grep_files` / `glob_files` / `list_files`。

## Session switcher & 多会话并行 (2026-12-14 重构)

`core/SessionStore`（`<workplace>/analysis-runs/sessions.json`，最多 30 会话/会话内 200 轮）
按 session 划分主动分析对话；`protect(sid)` 现为**受保护 id 集合**（打开/运行中的会话都不被
trim 淘汰），`unprotect(sid)` 在会话关闭/客户端解绑时解除。`AgentApiClient.switchSession(id)`
只换 `currentSessionId` 不销毁运行时——AgentScope 按 sessionId 保存会话状态，切回即续聊。
旧 `analysis-runs.json` 在首次加载时按「相邻 run 间隔 <60min 归同会话」迁移成 sessions.json。

**多会话工作区**（`ui/active/ActiveSessionWorkspace`，用户 2026-12-14 要求，Claude Code desktop
风格）：`AIAnalyzerTab` 的主动卡片里放工作区 = 左侧可折叠会话栏 + 右侧 `CardLayout`，每个打开的
会话拥有独立的 `ActiveAnalysisPanel`、ACTIVE `AgentApiClient`、ORGANIZER `AgentApiClient` 和
`OrganizerCoordinator`，因此**多个会话可以并行运行**（后台会话的 Loop/整理继续跑），切换只是切换
查看对象。会话列表来自 `SessionStore`；未打开的会话点开时按 sid `bindProjectAt(ctx, sid)` 新建
客户端（AgentScope 状态按 sid 保存，上下文可续）；「新会话」用 `bindProjectKeepingSession` 保留
构造时新生成的 sid。同时打开的会话上限 8 个，超出的空闲会话被关闭（记录保留，可再点开）。
绑定不读取项目状态里的「上次会话」的变体：`bindProjectAt(ctx, sid)`（固定 sid）与
`bindProjectKeepingSession(ctx)`（保留客户端自身 sid）；旧的 `bindProject(ctx)` 语义不变。
`AgentApiClient` 的 `apiClient`/`organizerClient` 字段现在只是**配置载体**（SettingsPanel 扇出
目标），实际分析由各会话客户端执行；`getActiveApiClient()` 返回选中会话的客户端。
配置扇出：`SettingsPanel.syncApiConfigToSidebar()` 通过 `SettingsHost.extraAgentClients()`
把快照应用给所有打开会话的客户端；每次运行前 `ActiveSessionWorkspace.Host.applyConfigToSession`
会把 UI 当前配置推给该会话的两个客户端。预热 `scheduleWarmup()` 也遍历 `extraAgentClients()`。
「清理 Agent 记忆」对全部会话客户端 `purgeAgentMemory()`，随后 `reloadSessionsAfterPurge()`
重建工作区（界面轮次保留）。旧下拉/新会话/删除按钮已从 `ActiveAnalysisPanel` 头部移除
（`sessionCombo` 仅作为不可见的数据模型保留，供既有恢复逻辑与测试使用）。
删除会话：先停止运行时，删 `SessionStore` 记录，再后台 `deleteSessionState(sid)` 并关闭客户端。

**会话标题（2026-12-14，用户要求可自定义 + AI 自动生成）**：`SessionStore.Session` 新增
`titleLocked`（旧 sessions.json 缺字段按 false 读）；`renameSession(sid,title)` 手动重命名并定型，
`autoTitleSession(sid,title)` 仅在未定型时生效、成功后同样定型；`addTurn`/`touchSession` 只在未定型时
用请求派生的标题覆盖（此前每轮都会覆盖，手动标题必然被冲掉）。UI 双击会话行或右键菜单「重命名…」
弹输入框。首轮完成回调里 `ActiveSessionWorkspace.maybeAutoTitle` 在后台线程用
`core/SessionTitleGenerator`（直接走 `AgentScopeModelFactory` 模型的一次无工具 chat 调用，不构建
HarnessAgent/MCP）生成 6-16 字标题，失败静默、下轮重试。会话侧栏用 JPanel 双行渲染器
（不用 JLabel HTML——Burp 的 LAF 实测把 HTML 源码当纯文本显示）。

## 模型思考强度 (thinking effort, 2026-12-14)

配置 → 基础配置的「思考强度」下拉：默认（不发送）/ 低 / 中 / 高；模型元数据声明了档位时下拉自动扩展
（2026-12-15：`ModelListFetcher.EFFORT_LEVELS = none/minimal/low/medium/high/extra/xhigh/max`，
解析出的 efforts 按此顺序；`SettingsPanel.refreshThinkingEffortOptions` 按条目重建下拉、保留已选值，
无元数据回退静态 低/中/高）。链路：
`PluginSettings.thinkingEffort` → `SettingsPanel`(saveSettings/applySettings/updateApiClientConfigForAnalysis)
→ `AgentConfig.thinkingEffort` → `AgentConnectionConfig`（快照组件）→ `AgentApiClient`/
`PassiveScanApiClient.applySnapshot` → `AgentScopeModelFactory.create(..., thinkingEffort)`。
映射：OpenAI 兼容/OpenCode/DeepSeek → 顶层 `reasoning_effort=<档位原样>`（默认不发；OpenCode Go 网关
是 OpenAI chat 兼容，DeepSeek 系最高档是 `max`，部分模型对 effort + reasoning_content 回显组合敏感会 400）；
DashScope → `enableThinking(true)` + `thinking_budget`（minimal/low=1024, medium=4096,
high/extra/xhigh/max=8192；none 不发；只设 budget 不开开关会抛 IllegalStateException，两者必须成对）；
Anthropic 暂不支持（2.0.5 丢 thinking 签名，回放会 400，仅记录日志）。自定义参数 JSON 里的
`reasoning_effort`/`thinking_budget` 后应用、优先级更高。
「获取模型」现在用 `ModelListFetcher.fetchModelsDetailed` 尽力解析各家元数据
（supported_parameters / capabilities / reasoning_effort(s) 等），在「思考强度」旁提示；多数
官方 `/models` 没有该元数据，此时提示未知、下拉仍可手选。基础配置表单限宽 700px 左对齐
（GridBag 第 1 列 weightx=1.0 会把输入框拉伸到整窗宽）。


## Projects (按项目管理，2026-11-26)

- `project/ProjectManager`：项目增删改与切换。默认项目的数据目录 **就是工作区根**（升级前的数据原地可用，
  零搬迁）；新项目在 `<工作区>/projects/<id>/`；元数据 `projects/<id>/project.json`、`state.json`
  （各角色上次的 sid），`projects/last-project.json`；删除移入 `projects/.trash/`。
- `project/ProjectContext`：一个打开的项目 = `GraphStore` + `SessionStore` + `AgentDigestStore` + 目录
  （`dataDir`/`agentWorkspace`/`cacheDir`/`artifactsDir`/`agentStateHome`/`chatHistoryFile`）。
  **规则：任务开始时取一次 context 并一直使用**（流量入队、分析、整理轮、UI 弹窗）。切换项目不关闭旧
  context，迟到写入落回原项目；删除项目后 context 关闭，写入丢弃且绝不重建目录。
- `GraphStore`/`SessionStore`/`AgentDigestStore` 已**去单例**（没有 `getInstance()`），漏改会编译失败。
  `GraphStore.close()` 是终态（`GraphClosedException`）；「清理缓存」用 `releaseFile()`。
- 非默认项目的 AgentScope 状态目录是 `<项目>/.agent-state/<agentName>`（`Builder.stateStoreDir`）；
  默认项目保持 `~/.agentscope/state`，旧会话可续聊。**不要放进 `.agents/<role>`**（purge 会整目录删除）。
- `AgentApiClient.bindProject(ctx)`：取消在途流、丢弃运行时、恢复该项目该角色上次的 sid、换订阅、
  bump `projectEpoch`；SIDEBAR 还清共享聊天历史。多会话用 `bindProjectAt(ctx, sid)`（固定会话）与
  `bindProjectKeepingSession(ctx)`（保留新生成的 sid），二者同样会 unprotect 旧会话并保护新 sid。
  系统提示词附加项目块（名称/说明/目标范围，范围外禁止
  主动发请求）。被动侧 `PassiveScanApiClient` 每个项目一个 `ReActAgentRuntime`。
- 被动扫描：`ScanResult`/会话批次在入队时捕获项目；去重键、seenEndpoints、批次 key 都带项目 id；
  项目设了目标范围时范围外流量不入图也不扫描；结果表只显示当前项目，「清空」只清当前项目。
- 切换流程（`AIAnalyzerTab.switchProject`）：停主动/整理/侧栏 → 后台限时等待收尾 → `switchTo` →
  三个客户端 `bindProject` → EDT 上 `ActiveAnalysisPanel.resetForProject()` 与重建被动表。被动扫描不停。
- 工作区根只在回车/失焦/浏览/加载设置时生效（旧实现逐键推送，半截路径会换库并销毁运行时）。
  `AIAnalyzerTab` 在设置加载后才绑定客户端，未确定根之前不得读写回落目录。
- `AIExtension` 把当前项目 id 存进 Burp 项目文件（`extensionData` 的 `ai-analyzer.projectId`）：
  打开哪个 .burp 回到对应项目；没绑定过的落盘 Burp 项目回到默认项目；临时项目沿用上次项目。
- 已删除 8.3 短路径转换（`normalizePath`）：它用 UTF-8 解码 GBK 输出，含空格的中文路径会被改坏。

## AssistantBlock interleaved layout (文本/工具交错)

`AssistantBlock` is a vertical flow of `TextSection` (JTextPane) and `ToolRow` components in
**arrival order** — a line of analysis, then its tool rows, then the next analysis line (CC
style). `append` streams into `currentText`; `addTool` flushes pending text, inserts the row,
then opens a new TextSection (`sectionBaseOffset` = buffer length at that moment, so each
section renders only its own slice). START→END pairing rule: scan back for a same-named
ToolRow skipping only *blank* TextSections between; anything else (new text) terminates the
pair → new call gets a new row. `finish()` renders **each section independently** as Markdown
(failures fall back to plain text and are logged to AppLogBuffer — previously swallowed
silently, which is why "Markdown 完全没渲染" was invisible). `text()` still returns the
concatenated full buffer for session persistence. Covered by `ChatTimelineInterleaveTest`.
MarkdownRenderer paragraph/list spacing: blank line between paragraphs and after lists,
blank line before headings (was single 
 — the "分析都没有换行" complaint).

## Active-mode rendering contract

`ActiveAnalysisPanel` renders into its own `ChatTimeline`; there is **no shared result pane
anymore** (`setActiveMode(active, prompt)` — the target-pane parameter and `getResultPane()` are
deleted; `AIAnalyzerTab` no longer assigns `resultTextPane` in active mode). Passive-mode
「开始分析」switches to the active card before running. History replay snapshots the live
timeline (`showHistoryMode`/`restoreLive`) instead of destroying it. AssistantBlock streams
plain-text deltas per tick (O(1)) and renders full Markdown once at finish — the old
every-tick full re-parse was O(n²).

## OpenCode Go provider (opencode.ai)

`ApiProvider.OPENCODE_GO`（显示名「OpenCode Go」）走 OpenAI chat 协议，默认 URL
`https://opencode.ai/zen/go/v1`。网关（Cloudflare 后面）有两个硬校验（实测 2026-11）：
`/v1/chat/completions` 缺 `x-opencode-session` → 400 MissingSessionID；无 User-Agent 被 CF 拒。
`core/OpenCodeHeaderTransport` wraps the OkHttp transport (OpenAIChatModel.Builder.httpTransport)
injecting a per-model-instance stable session id + UA — only when the URL host is opencode.ai;
client-supplied x-opencode-session passes through. `/v1/models` does NOT need the session header
(Bearer + UA suffice; ModelListFetcher adds the UA). `ApiProvider.normalize(provider, apiUrl)`
migrates old「OpenAI兼容 + opencode.ai URL」configs to OPENCODE_GO at both factory call sites.
Covered by `OpenCodeHeaderTransportTest`.

## Known bugs & quirks

- **Every checkbox action listener MUST call `apiClient.setXxx()`** — not just toggle UI state. `enableCustomMcpCheckBox` was missing this (fixed), check new additions
- **`applySettings()` must mirror `saveSettings()`** — `tokenBudgetTokens` and `enablePlanMode` were saved to file but never restored to runtime (fixed). Any new PluginSettings field needs entries in both methods
- **Windows shell paths**: `SkillToolExecutor.tokenizeArgs()` used to eat backslashes (fixed). Backslash only escapes before `"`, `\`, `'`
- **Shell/Python toggle conflation**: `disableShellTool()` was once gated on `!enableCliTool && !enablePythonScript` (fixed to `!enableCliTool`); `enablePythonScript` + `PythonScriptTool` + its UI checkbox were later deleted entirely — the switch controlled nothing (the tool was never registered)
- **PassiveScanApiClient**: `enableThinking` was a dead field (deleted). System prompt cache hash was missing MCP/filesystem toggles (fixed). `apiProvider` was not restored from settings (fixed)
- **Settings file** (`ai_analyzer_settings.dat` + `~/.burp_ai_analyzer_settings`) is **JSON** via
  `PluginSettings.saveTo()` / `loadCompat()`. Adding/removing fields is safe: Gson invokes the no-arg
  constructor (missing fields keep defaults) and `normalize()` clamps invalid values. Old Java-
  serialized files are still readable — `loadCompat` detects the `0xACED` magic and reads them
  natively, falling back to local-descriptor substitution only on `InvalidClassException`.
  `serialVersionUID = 9L` remains only for that legacy path; do not go back to `ObjectOutputStream`
  for settings.
- **`useAgentScope`** was a serialized dead field never read anywhere (deleted). Remove any future dead field from PluginSettings or it pollutes the file forever
- **`enableUnrestrictedCliTool`** was another one (deleted): stored in settings, shuttled between both API clients, drove a checkbox — but neither the Harness native `execute` tool nor our `ShellExecTool` ever read it. **There is no command-level whitelist anywhere.** The CLI tab's「工具白名单」is only injected as a soft suggestion into the system prompt (`cliToolPrompt`/`cliWhitelist`); nothing intercepts commands. Don't let the UI imply enforcement
- **DeepSeek thinking models** need `reasoning_content` on **every** assistant message that carries
  `tool_calls`, including older turns (official API returns 400 otherwise; verified 2026-11).
  `AgentScopeModelFactory` auto-detects DeepSeek (model name `deepseek*` or URL containing `deepseek`)
  and installs `DeepSeekReasoningFormatter` (extends `OpenAIChatFormatter`; keeps real reasoning,
  pads assistant messages whose reasoning is missing with an empty string — the official API accepts
  empty — and `supportsStrict=false`). This mirrors upstream's own fix, which landed in 2.0.5's
  `compat.deepseek.DeepSeekFormatter` (verified in bytecode: `applyDeepSeekFixes` now pads empty
  string). Keeping our own formatter remains deliberate: it also forces `supportsStrict=false` and
  preserves real reasoning. Covered by `DeepSeekReasoningPassthroughTest`,
  `DeepSeekToolLoopReasoningTest`, and `DeepSeekHarnessLoopReasoningTest` (long loop + compaction,
  local fake server).
- **Model list & provider URLs**: `core/ModelListFetcher` normalizes the models endpoint
  (`…/v1`, `…/api/v1`, or a pasted full endpoint all collapse to one `/models`), uses
  `x-api-key` + `anthropic-version` for Anthropic (Bearer is only added for non-`anthropic.com`
  gateways), and accepts both `{data:[{id}]}` and `{models:[{name|id}]}`. Do not append `/v1`
  blindly — that produced the historical `/v1/v1/models` 404. `AgentScopeModelFactory.normalizeAnthropicBaseUrl`
  strips a user-supplied `/v1` or `/v1/messages` because the official Anthropic SDK appends its own path.
  **OpenAI Responses (`/v1/responses`) is not supported**: AgentScope 2.0.x has no Responses client and
  the plugin intentionally does not implement one (decision 2026-11); use an OpenAI-compatible
  chat/completions endpoint instead.
- **Lazy init + background warm-up**: each role builds its model/Toolkit/MCP on first analysis
  (`ensureAgentScopeInitialized`), and `HarnessAgent` is built one step later on the first `chat()`
  (`getOrCreateHarnessAgent`). `SettingsPanel.scheduleWarmup()` runs 2.5s after settings load/save on
  a daemon thread and calls `warmup()` on ACTIVE, SIDEBAR, ORGANIZER and passive clients, which build
  the runtime and agent in the background **without sending an LLM request**.
  Warm-up skips when the API key is blank or an analysis is in flight.
- **Model HTTP retries**: `AgentScopeModelFactory.MODEL_RETRY` overrides AgentScope's 3-attempt
  default with 10 attempts, 3s initial backoff → 60s max (multiplier 2.0), reusing
  `ExecutionConfig.MODEL_DEFAULTS.getRetryOn()` so 4xx errors are not retried endlessly.
- **流式中途错误兜底（2026-12-16）**：AgentScope 的 `ModelUtils.applyTimeoutAndRetry` 只在首个可见内容之前重试
  （`hasVisibleContent` 后跳过，日志 "Skipping retry ... visible content was already emitted"）。
  SSE 读超时（OkHttp 默认 readTimeout=5min）常发生在 thinking/text/tool_call 已流出之后，曾导致整轮直接停掉。
  `AgentScopeAgentRuntime` / `ReActAgentRuntime` 现增加运行时级自动重试：仅当本次模型调用已流出可见内容
  （`attemptHadOutput`）且 `StreamRetryPolicy.isRetryable`（传输层无状态码/IO/超时、408/425/429/5xx；
  其余 4xx 与编程错误不重试）时，发出 `RuntimeEvent.retrying`、清空流式缓冲、指数退避（默认 4 次，
  2s→30s），再用 `agent.streamEvents(List.of(), ctx)` 空输入复用 AgentScope 已持久化/缓存的会话状态继续
  （失败调用的半截输出不会进会话状态，已执行工具不重跑；无内容的前置错误交给模型级 10 次重试，不叠加）。
  每次模型调用开始发出 `RuntimeEventType.MODEL_START`；`AgentApiClient` 据此打检查点（`responseAcc` 长度 +
  `RunTranscript.mark()`），收到 `RETRYING` 时回滚 `responseAcc`/transcript 并经 `modelBehavior`
  `ATTEMPT_START`/`RETRYING` 通知 UI（`ActiveAnalysisPanel`/`ChatPanel` 对这两类消息用 `invokeAndWait`
  同步在 EDT 上执行 `AssistantBlock.checkpointAttempt()/rollbackAttempt()`，只丢失败尝试新增的文本/工具行，
  保留此前已完成的工具与文本；被动 `PassiveScanApiClient` 与 `OrganizerCoordinator` 回滚各自文本累积器）。
- **MCP init timeouts** (`AgentScopeMcpManager`): stdio keeps 30s (uvx may download), local HTTP is
  5s, remote HTTP is 8s; per-mode handshakes slower than 1.5s are logged to AppLogBuffer. The old
  30s HTTP timeout made one dead MCP endpoint stall the first analysis.
- **Passive scan traffic sources**: `PassiveScanManager` registers a global `HttpHandler` (live traffic,
  not a backfill of Proxy history) and filters by `responseReceived.toolSource().toolType()`.
  Default is `PROXY` only; `passiveScanToolSources` (CSV of ToolType names) plus the checkboxes in
  the「请求分析」passive-scan settings bar (Proxy / Repeater / Scanner-Crawler / Intruder / Extensions)
  enable the other sources. `SettingsHost.refreshPassiveScanSources()` keeps the checkboxes in sync
  after settings load.
  Keep `EXTENSIONS` off by default — the plugin's own tool traffic would re-enter analysis and can loop.
  An empty selection falls back to `PROXY`. Covered by `PassiveScanManagerTest` (流量来源) and
  `SettingsPanelToolSourcesTest`.
- **Performance hot paths (do not regress)**: the global `HttpHandler` and per-analysis helpers must
  never materialize whole messages. `PassiveScanTask.shouldSkipRequest` reads only `Content-Type`
  headers (old `response().toString()` serialized entire response bodies on Burp's traffic thread);
  `RequestFingerprint.bodyDigest` skips bodies >256KB; `GraphStore.observe/observeResponseMeta` use
  `body().length()`/`subArray(0, 256KB)` instead of `bodyToString()`; passive graph observation skips
  static binaries (images/fonts/media/archives) while keeping JS/CSS/source maps. `RequestSourceDetector`
  must not call `api.proxy().history()` per analysis — use `ProxyHttpRequestResponse.id()`/class names.
  Sidebar `ChatPanel` renders through the same `ChatTimeline` as the active panel (assistant blocks
  throttle streaming internally; thinking is capped at 8k chars in the panel) and Burp Output only
  gets event types/lengths — never args/thinking/HTTP content.
- **Legacy Java-serialized settings**: removing a field needs no `serialVersionUID` bump; native deserialization ignores extra stream fields. The substitution fallback only exists for UID mismatches.
- **Cross-cutting bugfixes from the 2026-11 deep audit** (7月以来全部新功能对抗式复查): GraphStore.fingerprint uses
  `body().subArray(0,4096)` (was full `bodyToString()` — GB-scale allocation on large archives, OOM kills the
  graph-observe thread since `catch(Exception)` misses `Error`); `graph_record_analysis_fact` generates a unique sid
  per call (constant agent-name sid collapsed ALL organizer facts into one node and dropped every summary after the
  first); `GraphStore.addHumanNode` writes child→parent edges in the child-is-source direction for
  BELONGS_TO/INDICATES/SUPPORTS/DERIVED_FROM/CALLS/SUGGESTS/RELATED_TO (dialog previously inverted them, nesting the
  whole site under the new node); note edits bump the version and broadcast (`bumpNoteVersionAndUpdate`) so
  `since_version` readers re-fetch human corrections; legacy notebook import defers (no phantom `https://host:443`
  root, `markLegacyImportRetry` re-arms the guard) when no matching root exists; host is lowercased in
  `GraphNormalizers.parse`/`rootOf`/`originOf`/`hostOf` (mixed-case Host header split one site into two roots);
  sidebar save-note reports dedupe truthfully; sourceMappingURL tail-probe (last 4KB) for large bundles.
  **Sidebar「新会话」no longer purges the shared `<workspace>/<user.name>` file root** — it deletes only
  MEMORY.md/memory/agents-<agentName> (the old purge destroyed ACTIVE/ORGANIZER files and evicted tool results
  mid-run). Passive-mode「开始分析」switches to the active card first (output previously rendered into the hidden
  card — minutes with zero visible feedback). fetch_url blocks IPv4-mapped IPv6 literals (`::ffff:169.254.169.254`,
  hex form too) and redirect hops re-check. CustomMcpConfigParser never throws on odd JSON shapes (primitive-only
  reads + runtime catch → empty list; the old raw `getAsString` UnsupportedOperationException took down the whole
  passive tab at plugin load). PassiveScanApiClient parses MCP JSON via `parseCustomMcpQuietly`. Burp MCP goes
  through `acquireSharedClient` with auth in the key (was raw `endpointClient` — one transient listTools failure
  could cross-kill the shared connection; token changes never applied). stdio MCP env is actually passed to the
  child (`stdioTransport(cmd, args, envMap)` — env was parsed but silently dropped; key includes env hash).
  `startPassiveScan` starts the producer before `isRunning`, and config sync runs inside the try (half-started
  checkbox states). `analyzeBatch` checks the token budget (was the only spend site without the gate).
  ActiveAuditManager/runtime disposal wired to extension unload (`disposeForUnload`). API-profile delete persists
  immediately. (BatchFuzzTool was deleted 2026-11-17 on user request — fuzzing is better done via agent-written scripts; curl_get/curl_post thin wrappers also removed, keeping only `curl_send_request` as the Burp-MCP fallback.) Google CSE parsing has
  isJsonNull guards. Organizer gets an auto-approve confirm handler
  (plan_exit was silently DENIED for it — with Plan Mode saved on, the organizer could never reach
  organizer_finish). Digest injection skips auto-continue rounds (was re-prepended every round, N copies in
  persistent history). Tool-arg summaries no longer emitted as textDelta (polluted digest/handoff). 停止 during
  the queued-continue window aborts the round (`isStopped` check in the continue lambda). `resetLoop` clears
  lastGaps (first round of a new session was killed as “no progress”). Interject returns false while
  `currentSession == null` (init window used to report success while dropping the message). Organizer re-reads
  the OrganizerTool after runTurn (settings rebuild swaps instances mid-round). AnalysisRunStore exposes a
  lock-free immutable snapshot (EDT no longer blocks on multi-MB saves) and callers pass real method/url.

## Project structure

```
src/com/ai/analyzer/
├── core/          AIExtension, AgentApiClient, AgentConfig, PluginSettings, SystemPromptBuilder
├── agent/
│   ├── runtime/   AgentScopeAgentRuntime, RuntimeEvent, StreamSession
│   ├── skills/    SkillToolExecutor (ProcessBuilder), SkillManager, ExecutionPolicy
│   └── mcpclient/ AgentScopeMcpManager (BurpMCP/RAG/Chrome/custom MCP registration)
├── ui/            AIAnalyzerTab (main panel), ChatPanel, ActiveAnalysisPanel
├── scan/
│   ├── pscan/     PassiveScanManager + PassiveScanApiClient + ScanResult
│   ├── active/    ActiveAuditManager (Burp Scanner bridge)
│   └── rulesmatch/ Hardcoded regex rules (35+ vuln families)
├── tools/         BurpExtTools (intruder), WebSearchTools (tavily/google/ddg)
└── util/          MarkdownRenderer, JsonParser, HttpFormatter, DebugContext
```

## Important conventions

- `PassiveScanApiClient` mirrors `AgentApiClient` but lags behind — when adding features to one, replicate in the other
- Plugin has multiple constructors with long parameter lists — prefer setter chaining over new constructors
- `AgentConfig` vs `PluginSettings` vs direct fields on `PassiveScanApiClient`: three ways of storing the same config. Don't add a fourth
- Markdown rendering in the sidebar timeline happens once per assistant block at `finish()`
  (`ChatTimeline.AssistantBlock` streams plain text and renders Markdown at the end); streaming
  re-parsing every tick was the old O(n²) path and must not come back
- **Never let tests touch the real chat history** (`~/.burp_ai_chat_history.dat`). Any test that constructs `ChatPanel` must set
  `-Dburp.ai.chatHistoryFile=<temp>` first (see `SharedChatHistoryCursorTest`), otherwise assertion text is persisted and the
  running Burp instance replays it as chat history on next start. `ChatPanel` also filters the legacy test marker on load/save/render.
