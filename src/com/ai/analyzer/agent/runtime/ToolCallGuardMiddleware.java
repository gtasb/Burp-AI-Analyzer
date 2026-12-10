package com.ai.analyzer.agent.runtime;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.message.ToolUseBlock;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 工具调用调度守卫：在 ReAct 循环执行工具前修复模型的近义调用
 * （工具名别名、参数名偏差、headers 字符串、Windows 上的 bash 语法）。
 *
 * <p>动机（用户 2026-12-10 反馈）：模型在 Windows 上经常用 bash 语法调 execute、
 * Burp MCP 调用失败后原样重试、参数名写错导致整轮重来，浪费 token 与上下文。
 * 提示词层（SystemPromptBuilder 的执行环境/工具路由段）负责预防，
 * 本中间件负责兜底修复已经发出的近义调用。
 *
 * <p>实现约定：修复是保守的——只在目标参数不存在时搬运，不覆盖模型已给的规范参数；
 * 任何异常都原样放行，绝不能因修复逻辑中断工具链路。
 */
public final class ToolCallGuardMiddleware implements MiddlewareBase {

    private final Consumer<String> log;

    public ToolCallGuardMiddleware() {
        this(null);
    }

    public ToolCallGuardMiddleware(Consumer<String> log) {
        this.log = log;
    }

    @Override
    public Flux<AgentEvent> onActing(Agent agent, RuntimeContext ctx, ActingInput input,
                                     Function<ActingInput, Flux<AgentEvent>> next) {
        if (input == null) return next.apply(null);
        List<ToolUseBlock> calls = input.toolCalls();
        List<ToolUseBlock> repaired;
        try {
            repaired = ToolCallRepair.repairAll(calls, log);
        } catch (Exception e) {
            return next.apply(input);
        }
        if (repaired == calls) return next.apply(input);
        return next.apply(new ActingInput(repaired));
    }
}
