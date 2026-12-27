package com.zimdugo.push.infrastructure.webpush;

import com.zimdugo.push.config.PushReminderDispatchProperties;
import org.apache.http.impl.conn.SystemDefaultDnsResolver;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class WebPushHttpClientConfiguration {

    @Bean(destroyMethod = "close")
    public WebPushHttpClient webPushHttpClient(PushReminderDispatchProperties properties) {
        return new WebPushHttpClient(properties, SystemDefaultDnsResolver.INSTANCE);
    }
}
