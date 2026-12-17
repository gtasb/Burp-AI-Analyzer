package com.ai.analyzer.agent.runtime;

/**
 * 框架无关的 agent 运行时事件类型。
 *
 * <p>这层事件模型同时作为 LangChain4j 回调和 AgentScope {@code streamEvents()}
 * 类型化事件的统一投影，让 UI / 扫描管理器只依赖这一套语义，不直接耦合具体 agent 框架。
 *
 * <p>迁移完成后，AgentScope 的事件会被适配器翻译成这些类型。
 */
public enum RuntimeEventType {
    /** 文本增量（流式 chunk） */
    TEXT_DELTA,
    /** 模型思考增量（thinking） */
    THINKING,
    /** 工具调用开始 */
    TOOL_START,
    /** 工具调用结束（含结果） */
    TOOL_END,
    /** 回复整体完成 */
    REPLY_END,
    /** 错误 */
    ERROR,
    /** 子智能体相关事件（spawn / message / 完成） */
    SUBAGENT,
    /** 记忆 / 上下文压缩事件 */
    MEMORY,
    /** 一次模型调用的 token 用量（input/output/cached/total） */
    USAGE,
    /**
     * 本轮因人类插话（interrupt）提前收尾：AgentScope 合成
     * “I noticed that you have interrupted me” 结果并结束本轮。
     * 上层不得把它当作正常完成（例如不应触发轮末整理 agent）。
     */
    INTERRUPTED,

    /**
     * 插话后恢复执行：运行时已把队列里的人类消息作为下一轮输入送入。
     * 收到本事件说明本轮并未真正结束，它此后正常完成时仍应视为“已完成”
     * （触发轮末整理 agent，Loop 才能继续）。
     */
    RESUMED,

    /**
     * 一次模型调用开始（每次 reasoning 调用都会触发，流式重试后再次尝试也会重新触发）。
     * 消费方据此记录回滚检查点：若该次调用中途失败并触发 {@link #RETRYING}，
     * 只丢弃本次调用已产生但未完成的内容，之前已完成的工具调用/文本不受影响。
     */
    MODEL_START,

    /**
     * 流式模型调用遇到可恢复错误（如 SSE 读超时），运行时将丢弃当前未完成的
     * 模型调用输出并自动重试。事件 text 为可读的重试说明（第 N/M 次 + 错误摘要）。
     * 消费方应回滚到最近一次 {@link #MODEL_START} 检查点；不应把本轮当作失败。
     */
    RETRYING
}
