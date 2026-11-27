package com.ai.analyzer.core;

import org.junit.jupiter.api.Test;

import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;

/** 拉模型列表时只在同源内跟随重定向，Key 不会被带到别的主机。 */
class ModelListRedirectTest {

    @Test
    void only_same_origin_redirects_are_followed() {
        URI from = URI.create("https://api.example.com/v1/models");
        assertThat(ModelListFetcher.sameOrigin(from, URI.create("https://API.example.com/v2/models"))).isTrue();
        assertThat(ModelListFetcher.sameOrigin(from, URI.create("https://api.example.com:443/x"))).isTrue();
        assertThat(ModelListFetcher.sameOrigin(from, URI.create("https://evil.example.net/models"))).isFalse();
        assertThat(ModelListFetcher.sameOrigin(from, URI.create("http://api.example.com/models"))).isFalse();
        assertThat(ModelListFetcher.sameOrigin(from, URI.create("https://api.example.com:8443/models"))).isFalse();
    }
}
