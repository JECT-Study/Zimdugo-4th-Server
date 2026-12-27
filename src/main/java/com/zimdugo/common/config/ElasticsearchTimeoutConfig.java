package com.zimdugo.common.config;

import co.elastic.clients.transport.rest5_client.low_level.Rest5ClientBuilder;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.core5.util.Timeout;
import org.springframework.boot.elasticsearch.autoconfigure.ElasticsearchProperties;
import org.springframework.boot.elasticsearch.autoconfigure.Rest5ClientBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Elasticsearch 클라이언트는 응답 제한 시간을 0(무제한)으로 두고, 이 값이 spring.elasticsearch.socket-timeout을 덮는다.
 * 응답 없는 서버를 끝없이 기다리지 않도록 같은 설정값(기본 30초)을 응답 제한 시간에도 넣는다.
 */
@Configuration
public class ElasticsearchTimeoutConfig {

    @Bean
    public Rest5ClientBuilderCustomizer elasticsearchResponseTimeoutCustomizer(ElasticsearchProperties properties) {
        return new Rest5ClientBuilderCustomizer() {
            @Override
            public void customize(Rest5ClientBuilder builder) {
                // 응답 제한 시간은 아래 요청 설정에만 넣는다.
            }

            @Override
            public void customize(RequestConfig.Builder builder) {
                builder.setResponseTimeout(Timeout.of(properties.getSocketTimeout()));
            }
        };
    }
}
