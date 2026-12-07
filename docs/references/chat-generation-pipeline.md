# 消息生成链路文档

本文档描述从用户发送消息到 AI 回复完成的完整数据流，涉及的核心类与处理阶段。

## 核心类概览

| 类                          | 职责                          |
|----------------------------|-----------------------------|
| `ChatService`              | 入口与编排层，管理所有会话，对外暴露操作接口      |
| `ConversationSession`      | 单个会话的状态容器（引用计数、生成 Job、处理状态） |
| `GenerationLoop`           | 核心生成逻辑，驱动 Step 循环与工具调用      |
| `InputMessageTransformer`  | 发送给 API 前对消息列表的变换管道         |
| `OutputMessageTransformer` | 接收到流式 chunk 后对消息列表的变换管道     |

---

## 完整生成链路

```
用户发送消息
    │
    ▼
ChatService.sendMessage()
    ├── 取消上一个 Job（cancel + join）
    ├── finishInterruptedPendingTools()  // 补全上次被打断的 Tool 输出
    ├── preprocessUserInputParts()       // 对用户文本执行助手 regex 替换
    ├── 将 UIMessage(USER) 追加到 Conversation.messageNodes
    └── handleMessageComplete()
            │
            ▼
        GenerationLoop.generateText()      ← Flow<GenerationChunk>
            │  (最多 maxSteps=32 轮循环，默认值；ToolRuntimeLimits 可调)
            │
            ├─ [若无待处理 Tool] generateInternal()
            │       ├── 构建 internalMessages
            │       │       ├── System message（系统提示 + tool.systemPrompt；召回的记忆在最后一条用户消息的 `<context>` 块里，只在第 0 步计算）
            │       │       ├── limitContext() 按 contextMessageLimit 阶梯式裁剪历史
            │       │       └── InputTransformers 管道
            │       ├── 构建 TextGenerationParams
            │       └── 调用 Provider
            │               ├── stream=true → providerImpl.streamText() 逐 chunk emit
            │               └── stream=false → providerImpl.generateText() 一次返回
            │
            ├─ 每次收到 chunk → OutputTransformers.transforms() (实时)
            │                  → OutputTransformers.visualTransforms() → emit GenerationChunk
            │
            ├─ 生成完毕 → OutputTransformers.visualTransforms()
            │           → OutputTransformers.onGenerationFinish()
            │           → 设置 message.finishedAt
            │
            ├─ 检查最新消息中是否有未执行 Tool
            │       ├── 无 Tool → break（生成结束）
            │       ├── 有 Tool 且需要审批 → 设为 ToolApprovalState.Pending
            │       │                        → emit → break（等待用户审批）
            │       └── 有 Tool 且已审批 → 执行工具（见下）
            │
            ├─ 工具执行
            │       ├── Denied  → 输出 {"error": "denied by user"}
            │       ├── Answered → 直接使用用户提供的答案
            │       └── Auto / Approved → toolDef.execute(args)
            │               ├── 若输出超 32KB 且有 shell 权限 → 截断并写入文件
            │               └── CancellationException 必须向上传播（不能吞掉）
            │
            └─ 将执行结果写回 messages → emit → 继续下一 Step
                    (Tool 结果内联在 ASSISTANT 消息的 parts 中，不创建 TOOL 角色消息)

    ▼
onCompletion（Flow 结束或取消）
    ├── cancelLiveUpdateNotification()
    ├── 对所有消息 finishReasoning()（兜底）
    └── 若 App 不在前台 → sendGenerationDoneNotification()

    ▼
onSuccess
    ├── saveConversation()
    ├── generateTitle()    （异步，使用 titleModel）
    └── generateSuggestion()（异步，使用 suggestionModel）
```

---

## GenerationLoop 内部：一个回合（`TurnRun`）

`generateText()` 的公开签名、参数与 Flow 算子（`onStart` / `onCompletion` / `flowOn`）不变；`flow {}` 体只构造私有内部类
`TurnRun` 并调用 `runTurn()`，全部代码仍在 `GenerationLoop.kt` 一个文件里。回合跨步保留的状态（`messages`、`forcedStop`、
`exitedNaturally`、`deadlineMs`、`turnUsage` 等 21 个变量）是 `TurnRun` 的属性，名称与原来的局部变量相同；`TurnRun` 以
`FlowCollector by out` 委托给 flow 自己的 collector，所以每次 emit 的内容与顺序都不变。

| 方法 | 作用 |
|---|---|
| `runTurn()` | 规划（Planning Pass）→ 规划结束后才启动回合时钟（`turnStartMs` / `deadlineMs`）→ Step 循环 → `finishTurn()` |
| `stepGuards(stepIndex)` | 每步之前的检查：回合时限（`turn_budget`）、硬 token 上限（`token_budget`）、子代理上限、loop guard 次数（`loop_guard`）；返回 true 即结束循环 |
| `buildStepTools()` | 本步工具：完整的已限定列表 `toolsFull` 与请求实际展示的部分 `toolsInternal`（tool search）；`StepTools.dispatchable` 让被延迟的工具按名仍可调用 |
| `runModelStep(stepIndex)` | 一次模型请求及其提出的调用，每个调用经 `decideProposedCall`（安全底线、在场规则、审批卡片或授权） |
| `runToolBatch(...)` | 执行、拒绝或回答本步调用（运行前由 `refusalBeforeRun` 按固定顺序复查），把结果写回回复，附加步内提示，并可中途压缩 |
| `finishTurn()` | 记忆使用标记、停止原因、wrap-up 回复、轨迹行、回复上的最终标记 |

`runModelStep` 与 `runToolBatch` 返回 `StepOutcome`（替代原来的 `break` / `continue`）：`Proceed(calls)` 本步继续处理这些调用；
`Continue` 进入下一步（例如"完成前再看一眼"）；`Stop` 结束 Step 循环（得到回答、回复被截断、等待审批、`room_pass` 等），随后执行
`finishTurn()`。仍在等待审批且没有可恢复调用的回复在循环内直接结束；有可恢复调用（Approved / Denied / Answered）时跳过模型请求，
直接进入 `runToolBatch`。

---

## 阶段一：用户消息预处理

**入口**：`ChatService.preprocessUserInputParts()`

对用户输入的 `UIMessagePart.Text` 执行 `Assistant.replaceRegexes(scope=USER)`，即助手配置中 `AffectScope.USER`
的正则替换规则，用于规范化或脱敏输入文本。非文本 Part（图片、文档等）不参与处理。

---

## 阶段二：InputMessage 变换管道

**时机**：`generateInternal()` 构建 `internalMessages` 后，发送给 API 前调用。

变换器按顺序执行（`fold`），每个变换器接收上一个的输出：

| 顺序 | 变换器                            | 说明                                       |
|----|--------------------------------|------------------------------------------|
| 1  | `TimeReminderTransformer`      | 在用户消息前插入一条合成的用户消息（`isSynthetic`），写明当前时间（首条消息，或与上一条相隔较久时） |
| 2  | `PromptInjectionTransformer`   | 注入 ModeInjection 和 Lorebook 触发的提示词       |
| 3  | `PlaceholderTransformer`       | 替换消息中的 `{{placeholder}}` 占位符             |
| 4  | `DocumentAsPromptTransformer`  | 将文档附件转换为文本内容注入消息                         |
| 5  | `OcrTransformer`               | 对图片 Part 执行 OCR，将识别结果附加为文本               |
| 6  | `TemplateTransformer`          | 用 Pebble 模板引擎渲染消息（可访问 time/date/role 变量） |
| 7  | `WorkspaceReminderTransformer` | 若对话关联 Workspace，注入工作区路径提示                |

`PromptInjectionTransformer` 支持四种注入位置：

- `BEFORE_SYSTEM_PROMPT` / `AFTER_SYSTEM_PROMPT` — 插入到系统消息前后
- `TOP_OF_CHAT` — 插入到第一条用户消息前
- `BOTTOM_OF_CHAT` — 插入到最后一条消息前
- `AT_DEPTH` — 从最新消息往前数第 N 条处插入

---

## 阶段三：OutputMessage 变换管道

分三个时机调用：

| 时机                  | 方法                     | 说明                             |
|---------------------|------------------------|--------------------------------|
| 流式 chunk 到达时（实时）    | `transforms()`         | 真实变换，用于内部消息存储                  |
| 流式 chunk 到达时（UI 展示） | `visualTransforms()`   | 视觉变换，不影响实际存储（如流式 think tag 转换） |
| 生成完全结束后             | `onGenerationFinish()` | 最终后处理，如 base64 图片落盘            |

当前 Output 变换器：

| 变换器                                 | transforms            | visualTransform               | onGenerationFinish |
|-------------------------------------|-----------------------|-------------------------------|--------------------|
| `ThinkTagTransformer`               | —                     | ✓（`<think>` → Reasoning Part） | ✓（最终提取）            |
| `Base64ImageToLocalFileTransformer` | —                     | —                             | ✓（base64 → 本地文件）   |
| `RegexOutputTransformer`            | ✓（助手 regex OUTPUT 替换） | —                             | —                  |

---

## 阶段四：工具系统

### 工具注册顺序

`ChatApprovalController.buildConversationTools()`（生成与重跑路径共用）中按如下顺序构建工具列表：

1. **Search Tools**（`createSearchTools`）— 当 `settings.enableWebSearch = true` 时
2. **Local Tools**（`localTools.getTools(assistant.localTools)`）— 按助手配置启用：
  - `JavascriptEngine`：执行 JS 代码片段
  - `TimeInfo`：获取当前时间
  - `Clipboard`：读写剪贴板
  - `Tts`：文字转语音
  - `AskUser`：向用户提问（需审批）
3. **Conversation Tools**（`createConversationTools`）— `enableRecentChatsReference = true` 时，查询历史对话（`recent_chats` / `conversation_search`；deep-20 C17 恢复了此接线）
4. **Workspace Tools**（`createWorkspaceToolsIfReady`）— Workspace Shell 就绪时注入，含 `workspace_shell`
5. **Skill Tools**（`createSkillTools`）— 助手启用的 Skill 列表
6. **MCP Tools** — 所有已连接 MCP 服务器的工具，命名格式 `mcp__<8位hex服务器ID>_<服务器名>__<工具名>`
7. **Memory Tools**（`AgentMemory.buildTools`，由 `:app` 的 `AppAgentMemory` 实现；`GenerationLoop` 只接收工具列表）— `enableMemory = true` 时，支持记忆的增删改

### 工具审批状态机

```
Auto（默认）
    │ toolDef.needsApproval() == true
    ▼
Pending ──── 用户操作 ────► Approved → 执行工具
                       ──► Denied   → 返回拒绝错误
                       ──► Answered → 使用用户提供的文本作为结果
```

审批流程由 `ChatService.handleToolApproval()` 触发，更新状态后重新调用 `handleMessageComplete()`，`GenerationLoop` 检测到
`canResumeExecution` 的 Tool 后直接跳过本轮生成，进入工具执行阶段。

### 工具输出截断

工具输出超过 **32KB** 时截断（deep-20 F5 修正：无 Workspace 的助手同样截断）：

- 有 Workspace Shell：前 4KB 保留在消息中，完整输出写入 `filesDir/tool_outputs/{toolCallId}.txt`（workspace 内可通过 `/tool_outputs/` 读取），消息附带读取指令
- 无 Workspace：head+tail 内联截断并标注省略的字符数（`GenerationLoop` 的 in-band 分支）

---

## 阶段五：会话生命周期管理

`ConversationSession` 使用**原子引用计数**管理内存生命周期：

- `acquire()` / `release()` — UI 页面打开/关闭时调用
- `refCount == 0 && !isGenerating` — 触发 5 秒空闲超时后，`ChatService.removeSession()` 清理 session
- `setJob()` — 设置生成 Job，完成后自动置 null 并触发空闲检查

---

## 阶段六：后台通知

| 通知类型                 | 触发条件           | Channel                                    |
|----------------------|----------------|--------------------------------------------|
| Live Update（ongoing） | 生成过程中且 App 在后台 | `CHAT_LIVE_UPDATE_NOTIFICATION_CHANNEL_ID` |
| 生成完成                 | 生成结束且 App 在后台  | `CHAT_COMPLETED_NOTIFICATION_CHANNEL_ID`   |

Live Update 通知内容根据当前生成状态动态更新：

- 工具执行中 → 显示工具名与输入预览
- 推理中（Reasoning）→ 显示推理内容片段
- 写回复中 → 显示文本内容片段

---

## 关键文件路径

```
app/src/main/java/me/rerere/rikkahub/
├── service/
│   ├── ChatService.kt              # 编排入口
│   └── ConversationSession.kt      # 会话状态容器
└── data/ai/
    ├── GenerationLoop.kt           # 核心生成逻辑：generateText → TurnRun（依赖 AgentMemory/AgentLogSink/TurnTelemetry/ToolTracer 端口）
    ├── transformers/
    │   ├── Transformer.kt          # 接口定义与扩展函数
    │   ├── PromptInjectionTransformer.kt
    │   ├── TemplateTransformer.kt
    │   ├── TimeReminderTransformer.kt
    │   ├── ThinkTagTransformer.kt
    │   ├── RegexOutputTransformer.kt
    │   ├── DocumentAsPromptTransformer.kt
    │   ├── OcrTransformer.kt
    │   ├── Base64ImageToLocalFileTransformer.kt
    │   ├── PlaceholderTransformer.kt
    │   └── WorkspaceReminderTransformer.kt
    └── tools/
        ├── SearchTools.kt
        ├── ConversationTools.kt
        ├── WorkspaceTools.kt
        ├── SkillsTools.kt
        ├── MemoryTools.kt
        └── local/
            └── LocalTools.kt       # 本地工具注册表
```
## SOTA 轮 C 追加（2026-10-06）

### 规划（Planning Pass）
- `data/ai/PlanningPass.kt`：任务型回合（非推理模型、≥12 词或 ≥24 CJK 字、非 headless、开关 `enablePlanningPass`）在首步之前用快速模型生成 2-6 步计划。
- 计划文本经 `planBlock` 参数进入 `generateInternal` 的 volatile 尾部（缓存最大位置，仅线上请求，不落盘）；步骤以 `UIMessageAnnotation.Plan` 附在最终 assistant 消息上（聊天中折叠展示）。任何失败都退化为无计划运行。

### 反思（Reflection Retry）
- `data/ai/ReflectionPolicy.kt` + `ChatService.handleMessageComplete`：回合因 `max_steps`/`loop_guard` 强制结束（turn_budget 除外、headless 除外、每回合至多一次）时，快速模型输出 `GIVE_UP:`/`GUIDANCE:`。
- GUIDANCE → 以 `reflectionNote` 注入 systemAddendum、`maxStepsOverride=12` 重跑一次；GIVE_UP → 保留原有诚实停止并在消息上展示原因（`UIMessageAnnotation.Reflection`）。

### 流式语音（Streaming Voice）
- `TtsController` 为 Koin 单例；`TtsSentenceStreamer` 流式切句（跳过围栏代码块、CJK 立即断句、拉丁终止符需后随空白或收尾引号，短句合并、超长按上限切分）。
- `TTSAutoPlay` 在生成过程中逐句 `speak(flushCalled=false)` 追加播放，完成时只冲刷尾部（`ttsOnlyReadQuoted` 时回退整段朗读）；语音模式行提供"停止朗读"中断按钮（停止播放后会话循环自动恢复麦克风）。

### 上下文计量与轨迹
- 聊天顶栏 `ContextUsage` 芯片：上次请求 prompt tokens / 解析到的模型窗口，阈值随自动压缩设置变色；点开可查看详情并一键压缩。会话体积警告改为窗口相对（90%）。
- "为何这样回答"（`MessageTrace` + `MessageTraceSheet`）汇总：模型 / 耗时 / tokens（含缓存）/ 费用（provider 上报优先，否则按价格估算并标注 ≈）/ 工具 / 记忆 / 规划 / 反思 / 停止原因。

