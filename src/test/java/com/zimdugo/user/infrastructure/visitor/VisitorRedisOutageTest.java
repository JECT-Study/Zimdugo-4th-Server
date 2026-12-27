package com.zimdugo.user.infrastructure.visitor;

import static org.assertj.core.api.Assertions.assertThat;

import com.zimdugo.common.config.RedisClientConfig;
import io.lettuce.core.resource.ClientResources;
import jakarta.servlet.http.Cookie;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.data.redis.autoconfigure.DataRedisAutoConfiguration;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.io.FileSystemResource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

/** 운영 설정(application.yaml)과 실제 Redis로 Redis가 멈추거나 연결이 끊겼을 때의 동작을 확인한다. */
@Testcontainers(disabledWithoutDocker = true)
class VisitorRedisOutageTest {

    private static final String KEY = "auth:rt:1:sid";
    private static final int DISCONNECT_REPEATS = 5;

    @Container
    private static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7-alpine"))
        .withExposedPorts(6379);

    @AfterEach
    void resumeRedis() {
        if (REDIS.getDockerClient().inspectContainerCmd(REDIS.getContainerId()).exec().getState().getPaused()) {
            REDIS.getDockerClient().unpauseContainerCmd(REDIS.getContainerId()).exec();
        }
    }

    @Test
    void Redis가_멈춰도_요청은_기다리지_않고_돌아오면_방문을_기록한다() {
        contextRunner().run(context -> {
            StringRedisTemplate redisTemplate = context.getBean(StringRedisTemplate.class);
            redisTemplate.hasKey(KEY);
            CountDownLatch recorded = new CountDownLatch(1);

            try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
                VisitorInterceptor interceptor = new VisitorInterceptor(
                    event -> recorded.countDown(), redisTemplate, executor, Clock.systemUTC(), false);

                pauseRedis();
                MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/lockers/pin");
                request.setCookies(new Cookie("visitorId", "7d444840-9dc0-11d1-b245-5ffdce74fad2"));
                interceptor.preHandle(request, new MockHttpServletResponse(), new Object());
                assertThat(recorded.getCount()).isOne();

                resumeRedis();
                assertThat(recorded.await(10, TimeUnit.SECONDS)).isTrue();
            }
        });
    }

    @Test
    void Redis가_잠깐_멈췄다_돌아오면_기다리던_명령은_성공한다() {
        contextRunner().run(context -> {
            StringRedisTemplate redisTemplate = context.getBean(StringRedisTemplate.class);
            redisTemplate.opsForValue().set(KEY, "hash");

            pauseRedis();
            CompletableFuture<Void> resume = CompletableFuture.runAsync(
                this::resumeRedis, CompletableFuture.delayedExecutor(1, TimeUnit.SECONDS));
            assertThat(redisTemplate.opsForValue().get(KEY)).isEqualTo("hash");
            resume.join();
        });
    }

    @Test
    void 연결이_끊긴_직후의_명령은_거절되지_않고_재연결_뒤_처리된다() {
        contextRunner().run(context -> {
            StringRedisTemplate redisTemplate = context.getBean(StringRedisTemplate.class);
            redisTemplate.opsForValue().set(KEY, "hash");

            for (int i = 0; i < DISCONNECT_REPEATS; i++) {
                REDIS.execInContainer("redis-cli", "CLIENT", "KILL", "TYPE", "normal");
                assertThat(redisTemplate.opsForValue().get(KEY)).isEqualTo("hash");
            }
        });
    }

    @Test
    void 명령은_화면의_요청_제한보다_짧게_기다린다() {
        contextRunner().run(context -> assertThat(
            context.getBean(LettuceConnectionFactory.class).getClientConfiguration().getCommandTimeout()
        ).isEqualTo(Duration.ofSeconds(5)));
    }

    @Test
    void 장애가_길어져도_재연결_간격은_1초를_넘지_않는다() {
        contextRunner().run(context -> assertThat(
            context.getBean(ClientResources.class).reconnectDelay().createDelay(Integer.MAX_VALUE)
        ).isEqualTo(Duration.ofSeconds(1)));
    }

    private ApplicationContextRunner contextRunner() {
        return new ApplicationContextRunner()
            .withInitializer(VisitorRedisOutageTest::loadProductionProperties)
            .withConfiguration(AutoConfigurations.of(DataRedisAutoConfiguration.class))
            .withUserConfiguration(RedisClientConfig.class)
            .withPropertyValues(
                "spring.data.redis.host=" + REDIS.getHost(),
                "spring.data.redis.port=" + REDIS.getMappedPort(6379));
    }

    /** 테스트 클래스패스의 application.yaml이 운영 파일을 가리므로 파일 경로로 직접 읽는다. */
    private static void loadProductionProperties(ConfigurableApplicationContext context) {
        try {
            new YamlPropertySourceLoader()
                .load("production", new FileSystemResource("src/main/resources/application.yaml"))
                .forEach(context.getEnvironment().getPropertySources()::addLast);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
    }

    private static void pauseRedis() {
        REDIS.getDockerClient().pauseContainerCmd(REDIS.getContainerId()).exec();
    }
}
