package com.zimdugo.locker.infrastructure.realtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zimdugo.core.exception.BusinessException;
import com.zimdugo.locker.domain.realtime.LockerRealtimeAvailabilitySnapshot;
import com.zimdugo.locker.infrastructure.realtime.SeoulMetroLockerAvailabilityClient.RetrySettings;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

class SeoulMetroLockerAvailabilityClientRetryTest {

    private static final Duration SHORT_DELAY = Duration.ofMillis(10);
    private static final Duration LONG_LIMIT = Duration.ofSeconds(20);

    private final List<String> requestedPaths = new CopyOnWriteArrayList<>();
    private final CountDownLatch firstRequest = new CountDownLatch(1);
    private final CountDownLatch serverStop = new CountDownLatch(1);
    private ExecutorService serverExecutor;
    private HttpServer server;

    @BeforeEach
    void setUp() throws IOException {
        serverExecutor = Executors.newCachedThreadPool();
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(serverExecutor);
        server.start();
    }

    @AfterEach
    void tearDown() {
        serverStop.countDown();
        server.stop(0);
        serverExecutor.shutdownNow();
    }

    @Test
    @DisplayName("두 번째 쪽이 잠시 실패해도 그 쪽만 다시 받아 회차를 끝낸다")
    void retriesOnlyFailedPage() {
        respond((exchange, attempt) -> {
            boolean firstPage = exchange.getRequestURI().getPath().endsWith("/1/1/");
            if (attempt == 2) {
                send(exchange, 503, "busy");
                return;
            }
            send(exchange, 200, page(firstPage ? "TL1" : "TL2", 2));
        });

        List<LockerRealtimeAvailabilitySnapshot> lockers = client(SHORT_DELAY, LONG_LIMIT).fetchAll();

        assertThat(lockers).extracting(LockerRealtimeAvailabilitySnapshot::externalLockerId)
            .containsExactly("TL1", "TL2");
        assertThat(requestedPaths).containsExactly(
            "/key/json/getFcLckr/1/1/", "/key/json/getFcLckr/2/2/", "/key/json/getFcLckr/2/2/"
        );
    }

    @ParameterizedTest
    @ValueSource(ints = {408, 429, 500, 503})
    @DisplayName("일시 HTTP 오류는 두 번까지 다시 부른다")
    void retriesTransientStatus(int status) {
        respond((exchange, attempt) -> send(exchange, status, "busy"));

        assertFetchFails();

        assertThat(requestedPaths).hasSize(3);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"RESULT\":{\"CODE\":\"ERROR-500\"}}",
        "{\"RESULT\":{\"CODE\":\"ERROR-600\"}}",
        "<RESULT><CODE>ERROR-500</CODE></RESULT>",
        "{\"response\":{\"header\":{\"resultCode\":\"05\"}}}"
    })
    @DisplayName("일시 서버 오류 코드는 두 번까지 다시 부른다")
    void retriesTransientResultCode(String body) {
        respond((exchange, attempt) -> send(exchange, 200, body));

        assertFetchFails();

        assertThat(requestedPaths).hasSize(3);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"RESULT\":{\"CODE\":\"INFO-100\"}}",
        "<RESULT><CODE>INFO-100</CODE></RESULT>",
        "{\"RESULT\":{\"CODE\":\"ERROR-336\"}}",
        "{\"response\":{\"header\":{\"resultCode\":\"22\"}}}",
        "{\"response\": oops}",
        " "
    })
    @DisplayName("인증키, 요청 값, 호출 한도, 형식 오류는 다시 부르지 않는다")
    void doesNotRetryPermanentFailure(String body) {
        respond((exchange, attempt) -> send(exchange, 200, body));

        assertFetchFails();

        assertThat(requestedPaths).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 401, 403, 404})
    @DisplayName("나머지 4xx는 다시 부르지 않는다")
    void doesNotRetryClientError(int status) {
        respond((exchange, attempt) -> send(exchange, status, "no"));

        assertFetchFails();

        assertThat(requestedPaths).hasSize(1);
    }

    @Test
    @DisplayName("응답이 없으면 다시 부른다")
    void retriesReadTimeout() {
        respond((exchange, attempt) -> {
            if (attempt == 1) {
                serverStop.await();
            }
            send(exchange, 200, page("TL1", 1));
        });

        assertThat(client(SHORT_DELAY, LONG_LIMIT).fetchAll()).hasSize(1);
        assertThat(requestedPaths).hasSize(2);
    }

    @Test
    @DisplayName("응답 본문을 받다가 연결이 끊기면 다시 부른다")
    void retriesTruncatedBody() {
        respond((exchange, attempt) -> {
            String body = page("TL1", 1);
            if (attempt == 1) {
                exchange.sendResponseHeaders(200, body.length());
                exchange.getResponseBody().write(body.getBytes(StandardCharsets.UTF_8), 0, 20);
                exchange.getResponseBody().flush();
                throw new IOException("drop");
            }
            send(exchange, 200, body);
        });

        assertThat(client(SHORT_DELAY, LONG_LIMIT).fetchAll()).hasSize(1);
        assertThat(requestedPaths).hasSize(2);
    }

    @Test
    @DisplayName("회차 제한 시간을 넘기면 남은 재시도를 하지 않는다")
    void stopsRetryingAfterTimeLimit() {
        respond((exchange, attempt) -> send(exchange, 503, "busy"));

        assertThatThrownBy(() -> client(Duration.ofSeconds(5), Duration.ofSeconds(1)).fetchAll())
            .isInstanceOf(BusinessException.class);

        assertThat(requestedPaths).hasSize(1);
    }

    // 읽기에 막힌 스레드는 인터럽트로 풀리지 않으므로 다른 스레드에서 돌려야 제한 시간에 실패로 끝난다.
    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    @DisplayName("본문을 조금씩 끝없이 보내는 응답도 회차 제한 시간에 끊는다")
    void stopsSlowlyDrippingBody() {
        respond((exchange, attempt) -> {
            exchange.sendResponseHeaders(200, 0);
            while (!serverStop.await(20, TimeUnit.MILLISECONDS)) {
                exchange.getResponseBody().write(' ');
                exchange.getResponseBody().flush();
            }
        });
        long startedAt = System.nanoTime();

        assertThatThrownBy(() -> client(SHORT_DELAY, Duration.ofMillis(500)).fetchAll())
            .isInstanceOf(BusinessException.class);

        assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isLessThan(Duration.ofSeconds(5));
    }

    @Test
    @DisplayName("재시도를 기다리다 인터럽트되면 바로 멈추고 인터럽트 상태를 남긴다")
    void stopsRetryingWhenInterrupted() throws Exception {
        respond((exchange, attempt) -> send(exchange, 503, "busy"));
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> interrupted = worker.submit(() -> {
                assertThatThrownBy(() -> client(Duration.ofSeconds(15), LONG_LIMIT).fetchAll())
                    .isInstanceOf(BusinessException.class);
                return Thread.currentThread().isInterrupted();
            });
            assertThat(firstRequest.await(5, TimeUnit.SECONDS)).isTrue();

            worker.shutdownNow();

            assertThat(interrupted.get(5, TimeUnit.SECONDS)).isTrue();
            assertThat(requestedPaths).hasSize(1);
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    @DisplayName("이미 인터럽트된 상태면 다음 쪽을 부르지 않는다")
    void doesNotRequestPageWhenAlreadyInterrupted() {
        respond((exchange, attempt) -> send(exchange, 200, page("TL1", 1)));
        try {
            Thread.currentThread().interrupt();

            assertFetchFails();

            assertThat(requestedPaths).isEmpty();
        } finally {
            Thread.interrupted();
        }
    }

    private void assertFetchFails() {
        assertThatThrownBy(() -> client(SHORT_DELAY, LONG_LIMIT).fetchAll()).isInstanceOf(BusinessException.class);
    }

    private SeoulMetroLockerAvailabilityClient client(Duration initialDelay, Duration timeLimit) {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(1000);
        requestFactory.setReadTimeout(1000);
        RestClient restClient = RestClient.builder()
            .baseUrl("http://127.0.0.1:" + server.getAddress().getPort())
            .requestFactory(requestFactory)
            .build();
        return new SeoulMetroLockerAvailabilityClient(
            restClient, new ObjectMapper(), "key", 1, new RetrySettings(2, initialDelay, timeLimit)
        );
    }

    private void respond(Responder responder) {
        server.createContext("/", exchange -> {
            requestedPaths.add(exchange.getRequestURI().getPath());
            firstRequest.countDown();
            try (exchange) {
                responder.respond(exchange, requestedPaths.size());
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private String page(String externalLockerId, int totalCount) {
        return """
            {"response": {"header": {"resultCode": "00"}, "body": {"items": {"item": [{
              "lckrDtlId": "%s", "usePsbltySmttypeLckrCnt": 1,
              "usePsbltyMdtypeLckrCnt": 2, "usePsbltyLrtypeLckrCnt": 3
            }]}, "totalCount": %d}}}
            """.formatted(externalLockerId, totalCount);
    }

    @FunctionalInterface
    private interface Responder {
        void respond(HttpExchange exchange, int attempt) throws IOException, InterruptedException;
    }
}
