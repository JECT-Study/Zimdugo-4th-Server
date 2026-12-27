package com.zimdugo.user.infrastructure.config;

import com.zimdugo.user.infrastructure.visitor.VisitorInterceptor;
import java.time.Clock;
import java.time.ZoneId;
import java.util.concurrent.Executor;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
@Profile("!test")
@RequiredArgsConstructor
public class VisitorWebConfig implements WebMvcConfigurer {

    private static final ZoneId SEOUL_ZONE = ZoneId.of("Asia/Seoul");

    private final ApplicationEventPublisher eventPublisher;
    private final StringRedisTemplate stringRedisTemplate;
    private final Executor visitorLogExecutor;

    @Value("${visitor.cookie.secure:false}")
    private boolean visitorCookieSecure;

    @Bean
    public VisitorInterceptor visitorInterceptor() {
        return new VisitorInterceptor(
            eventPublisher,
            stringRedisTemplate,
            visitorLogExecutor,
            Clock.system(SEOUL_ZONE),
            visitorCookieSecure
        );
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(visitorInterceptor())
            .addPathPatterns("/api/**")
            .excludePathPatterns("/api/admin/**");
    }
}
