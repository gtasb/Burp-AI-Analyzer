package com.ai.analyzer.agent.runtime;

import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.message.ToolUseBlock;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 中间件契约：修复后的 ActingInput 必须传给 next（真正执行的那一层），
 * 无修复时原样透传。
 */
@DisplayName("ToolCallGuardMiddleware - 执行前修复")
class ToolCallGuardMiddlewareTest {

    @Test
    @DisplayName("rewrites_aliased_call_before_execution")
    void rewritesBeforeExecution() {
        ToolCallGuardMiddleware mw = new ToolCallGuardMiddleware();
        ActingInput input = new ActingInput(List.of(
                ToolUseBlock.builder().id("1").name("bash").input(Map.of("cmd", "dir")).build()));
        AtomicReference<ActingInput> seen = new AtomicReference<>();

        mw.onActing(null, null, input, next -> {
            seen.set(next);
            return Flux.empty();
        }).blockLast();

        assertThat(seen.get()).isNotNull();
        ToolUseBlock call = seen.get().toolCalls().get(0);
        assertThat(call.getName()).isEqualTo("execute");
        assertThat(call.getInput()).containsEntry("command", "dir");
    }

    @Test
    @DisplayName("clean_input_passes_through_unchanged")
    void cleanPassThrough() {
        ToolCallGuardMiddleware mw = new ToolCallGuardMiddleware();
        ActingInput input = new ActingInput(List.of(
                ToolUseBlock.builder().id("1").name("graph_overview")
                        .input(Map.of("root_id", "https://a")).build()));
        AtomicReference<ActingInput> seen = new AtomicReference<>();

        mw.onActing(null, null, input, next -> {
            seen.set(next);
            return Flux.empty();
        }).blockLast();

        assertThat(seen.get()).isSameAs(input);
    }
}
