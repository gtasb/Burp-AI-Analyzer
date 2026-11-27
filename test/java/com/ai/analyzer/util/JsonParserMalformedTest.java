package com.ai.analyzer.util;

import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThatCode;

/** 模型输出的畸形 JSON 不能让解析器死循环（工具参数解析在 agent 线程上）。 */
class JsonParserMalformedTest {

    @ParameterizedTest
    @ValueSource(strings = {"{\"a\": [}]}", "{\"a\": [,]}", "{\"a\": [ ] ] }", "{\"a\":}", "{: }", "{\"a\": [\"x\", }]}"})
    @Timeout(value = 3, unit = TimeUnit.SECONDS)
    void malformed_input_terminates(String json) {
        assertThatCode(() -> JsonParser.parseJsonToMap(json)).doesNotThrowAnyException();
    }
}
