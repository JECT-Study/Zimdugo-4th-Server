package com.zimdugo.common.config;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.SocketTimeoutException;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.elasticsearch.autoconfigure.ElasticsearchClientAutoConfiguration;
import org.springframework.boot.elasticsearch.autoconfigure.ElasticsearchRestClientAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class ElasticsearchTimeoutConfigTest {

    @Test
    void 연결만_받고_응답하지_않는_서버를_끝없이_기다리지_않는다() throws Exception {
        try (ServerSocket silentServer = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                    ElasticsearchRestClientAutoConfiguration.class,
                    ElasticsearchClientAutoConfiguration.class))
                .withUserConfiguration(ElasticsearchTimeoutConfig.class)
                .withPropertyValues(
                    "spring.elasticsearch.uris=http://127.0.0.1:" + silentServer.getLocalPort(),
                    "spring.elasticsearch.socket-timeout=300ms")
                .run(context -> {
                    ElasticsearchClient client = context.getBean(ElasticsearchClient.class);
                    assertTimeoutPreemptively(Duration.ofSeconds(10), () ->
                        assertThatThrownBy(client::info).hasRootCauseInstanceOf(SocketTimeoutException.class));
                });
        }
    }
}
