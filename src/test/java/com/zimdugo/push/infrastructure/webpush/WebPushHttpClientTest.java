package com.zimdugo.push.infrastructure.webpush;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zimdugo.push.config.PushReminderDispatchProperties;
import com.zimdugo.push.config.PushVapidProperties;
import com.zimdugo.push.domain.PushLocale;
import com.zimdugo.push.domain.PushNotificationType;
import com.zimdugo.push.domain.PushSubscription;
import com.zimdugo.push.domain.WebPushSendResult;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.Security;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.http.HttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.concurrent.FutureCallback;
import org.apache.http.impl.nio.client.CloseableHttpAsyncClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.test.util.ReflectionTestUtils;

@Timeout(30)
class WebPushHttpClientTest {

    private static final String PUBLIC_KEY =
        "BGgL7I82SAQM78oyGwaJdrQFhVfZqL9h4Y18BLtgJQ-9pSGXwxqAWQudqmcv41RcWgk1ssUeItv4-8khxbhYveM=";
    private static final String PRIVATE_KEY = "ANlfcVVFB4JiMYcI74_h9h04QZ1Ks96AyEa1yrMgDwn3";
    private static final String USER_AUTH = "AAAAAAAAAAAAAAAAAAAAAA";
    private static final String SLOW_HOST = "slow.push.test";
    private static final int MAXIMUM_CONCURRENT_DELIVERIES = 4;

    private final Set<Integer> clientPorts = ConcurrentHashMap.newKeySet();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final List<String> cookies = new CopyOnWriteArrayList<>();
    private final CountDownLatch concurrentRequests = new CountDownLatch(MAXIMUM_CONCURRENT_DELIVERIES);
    private final CountDownLatch hangingReleased = new CountDownLatch(1);
    private final CountDownLatch slowLookupStarted = new CountDownLatch(1);
    private final ExecutorService serverExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final ExecutorService deliveryExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private HttpServer server;
    private WebPushHttpClient httpClient;
    private WebPushJavaSender sender;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(serverExecutor);
        server.createContext("/", this::handle);
        server.start();
        sender = createSender(5_000L);
    }

    @AfterEach
    void tearDown() throws IOException {
        hangingReleased.countDown();
        httpClient.close();
        server.stop(0);
        serverExecutor.shutdownNow();
        deliveryExecutor.shutdownNow();
    }

    @Test
    @DisplayName("여러 번 보내도 HTTP 연결을 새로 만들지 않고 재사용한다")
    void reusesConnection() {
        for (int count = 0; count < 5; count++) {
            assertThat(send("/ok")).isEqualTo(WebPushSendResult.SENT);
        }

        assertThat(requests).hasSize(5);
        assertThat(clientPorts).hasSize(1);
    }

    @Test
    @DisplayName("같은 호스트로도 설정한 동시 발송 수만큼 연결을 열 수 있다")
    void opensConnectionsUpToConcurrentDeliveries() throws Exception {
        assertThat(sendConcurrently("/concurrent", MAXIMUM_CONCURRENT_DELIVERIES))
            .containsOnly(WebPushSendResult.SENT);

        assertThat(clientPorts).hasSize(MAXIMUM_CONCURRENT_DELIVERIES);
    }

    @Test
    @DisplayName("응답이 없어 취소한 요청은 연결을 돌려줘 다음 발송을 막지 않는다")
    void releasesConnectionsOfTimedOutRequests() throws Exception {
        httpClient.close();
        sender = createSender(1_000L);

        assertThat(sendConcurrently("/hang", MAXIMUM_CONCURRENT_DELIVERIES))
            .containsOnly(WebPushSendResult.RETRYABLE_FAILURE);

        assertThat(send("/ok")).isEqualTo(WebPushSendResult.SENT);
    }

    @Test
    @DisplayName("푸시 서비스가 쉬는 연결을 닫았으면 새 연결로 보낸다")
    void opensNewConnectionWhenIdleConnectionWasClosed() throws Exception {
        AtomicInteger accepted = new AtomicInteger();
        try (ServerSocket closingServer = new ServerSocket(0, 0, InetAddress.getLoopbackAddress())) {
            serverExecutor.submit(() -> respondOnceAndClose(closingServer, accepted));
            String endpoint = "http://localhost:" + closingServer.getLocalPort() + "/ok";

            assertThat(sendTo(endpoint)).isEqualTo(WebPushSendResult.SENT);
            TimeUnit.MILLISECONDS.sleep(300);
            assertThat(sendTo(endpoint)).isEqualTo(WebPushSendResult.SENT);
        }

        assertThat(accepted).hasValue(2);
    }

    @Test
    @DisplayName("리다이렉트 응답을 받아도 다른 주소로 요청하지 않는다")
    void doesNotFollowRedirect() {
        assertThat(send("/redirect")).isEqualTo(WebPushSendResult.RETRYABLE_FAILURE);

        assertThat(requests).containsExactly("POST /redirect");
    }

    @Test
    @DisplayName("응답 쿠키를 다음 요청에 싣지 않는다")
    void doesNotShareCookies() {
        send("/cookie");
        send("/cookie");

        assertThat(requests).hasSize(2);
        assertThat(cookies).isEmpty();
    }

    @Test
    @DisplayName("BouncyCastle이 등록되지 않은 기동 직후의 첫 발송도 성공한다")
    void sendsWhenProviderIsNotRegisteredYet() {
        Security.removeProvider("BC");

        assertThat(send("/ok")).isEqualTo(WebPushSendResult.SENT);
    }

    @Test
    @DisplayName("한 푸시 서비스의 주소 조회가 멈춰도 다른 발송의 응답을 제때 받는다")
    void receivesResponsesWhileAnotherLookupHangs() throws Exception {
        httpClient.close();
        sender = createSender(1_000L);

        Future<WebPushSendResult> waitingResponse = deliveryExecutor.submit(() -> send("/after-slow-lookup"));
        awaitRequests(1);
        Future<WebPushSendResult> slowLookup = deliveryExecutor.submit(() -> sendTo("http://" + SLOW_HOST + "/ok"));

        assertThat(waitingResponse.get(5, TimeUnit.SECONDS)).isEqualTo(WebPushSendResult.SENT);
        assertThat(send("/ok")).isEqualTo(WebPushSendResult.SENT);
        // 조회는 아직 멈춰 있으므로 제한 시간이 조회에도 적용되어야 여기서 끝난다.
        assertThat(slowLookup.get(5, TimeUnit.SECONDS)).isEqualTo(WebPushSendResult.RETRYABLE_FAILURE);
    }

    @Test
    @DisplayName("주소를 찾지 못한 발송만 실패하고 다음 발송은 성공한다")
    void failsOnlyDeliveryWithUnknownHost() {
        assertThat(sendTo("http://unknown.push.test/ok")).isEqualTo(WebPushSendResult.RETRYABLE_FAILURE);

        assertThat(send("/ok")).isEqualTo(WebPushSendResult.SENT);
    }

    @Test
    @DisplayName("대기 중 인터럽트된 요청도 연결을 돌려줘 다음 발송을 막지 않는다")
    void releasesConnectionsOfInterruptedRequests() throws Exception {
        List<Future<WebPushSendResult>> interrupted = new ArrayList<>();
        for (int index = 0; index < MAXIMUM_CONCURRENT_DELIVERIES; index++) {
            interrupted.add(deliveryExecutor.submit(() -> send("/hang")));
        }
        awaitRequests(MAXIMUM_CONCURRENT_DELIVERIES);
        deliveryExecutor.shutdownNow();

        for (Future<WebPushSendResult> delivery : interrupted) {
            assertThat(delivery.get(2, TimeUnit.SECONDS)).isEqualTo(WebPushSendResult.RETRYABLE_FAILURE);
        }
        assertThat(send("/ok")).isEqualTo(WebPushSendResult.SENT);
    }

    @Test
    @DisplayName("I/O 스레드가 메모리 부족 같은 오류로 끝나 클라이언트가 멈추면 다음 발송에서 새로 만든다")
    void replacesStoppedClient() throws Exception {
        assertThat(send("/ok")).isEqualTo(WebPushSendResult.SENT);
        CloseableHttpAsyncClient stoppedClient = currentClient();
        stopIoThread(stoppedClient);

        assertThat(sendConcurrently("/concurrent", MAXIMUM_CONCURRENT_DELIVERIES))
            .containsOnly(WebPushSendResult.SENT);
        assertThat(currentClient()).isNotSameAs(stoppedClient);
    }

    @Test
    @DisplayName("종료한 뒤에는 클라이언트를 다시 만들지 않는다")
    void doesNotReplaceClosedClient() throws Exception {
        CloseableHttpAsyncClient closedClient = currentClient();
        httpClient.close();

        assertThat(send("/ok")).isEqualTo(WebPushSendResult.RETRYABLE_FAILURE);
        assertThat(currentClient()).isSameAs(closedClient);
    }

    private CloseableHttpAsyncClient currentClient() {
        return (CloseableHttpAsyncClient) ReflectionTestUtils.getField(httpClient, "client");
    }

    private void stopIoThread(CloseableHttpAsyncClient client) throws InterruptedException {
        client.execute(new HttpGet("http://localhost:" + server.getAddress().getPort() + "/ok"), new OutOfMemoryCallback());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (client.isRunning() && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(10);
        }
        assertThat(client.isRunning()).isFalse();
    }

    private void awaitRequests(int count) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (requests.size() < count && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(10);
        }
        assertThat(requests).hasSize(count);
    }

    private InetAddress[] lookup(String host) throws UnknownHostException {
        if (host.equals("localhost")) {
            return new InetAddress[] {InetAddress.getLoopbackAddress()};
        }
        if (host.equals(SLOW_HOST)) {
            slowLookupStarted.countDown();
            // 운영체제의 주소 조회처럼 인터럽트해도 끝나지 않는다.
            awaitUninterruptibly(hangingReleased);
        }
        throw new UnknownHostException(host);
    }

    private WebPushJavaSender createSender(long timeoutMillis) {
        PushVapidProperties vapidProperties = new PushVapidProperties();
        vapidProperties.setPublicKey(PUBLIC_KEY);
        vapidProperties.setPrivateKey(PRIVATE_KEY);
        vapidProperties.setSubject("mailto:admin@zimdugo.com");
        PushReminderDispatchProperties properties = new PushReminderDispatchProperties();
        properties.setDeliveryTtlSeconds(60);
        properties.setDeliveryTimeoutMillis(timeoutMillis);
        properties.setMaximumConcurrentDeliveries(MAXIMUM_CONCURRENT_DELIVERIES);
        httpClient = new WebPushHttpClient(properties, this::lookup);
        return new WebPushJavaSender(
            new WebPushServiceFactory(vapidProperties), httpClient, new ObjectMapper(), properties
        );
    }

    private List<WebPushSendResult> sendConcurrently(String path, int count) throws Exception {
        List<Future<WebPushSendResult>> futures = new ArrayList<>();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int index = 0; index < count; index++) {
                futures.add(executor.submit(() -> send(path)));
            }
        }
        List<WebPushSendResult> results = new ArrayList<>();
        for (Future<WebPushSendResult> future : futures) {
            results.add(future.get());
        }
        return results;
    }

    private WebPushSendResult send(String path) {
        return sendTo("http://localhost:" + server.getAddress().getPort() + path);
    }

    private WebPushSendResult sendTo(String endpoint) {
        return sender.send(
            new PushSubscription(endpoint, PUBLIC_KEY, USER_AUTH, PushLocale.KO),
            PushNotificationType.END,
            1L,
            "서울역 물품보관함"
        );
    }

    private void handle(HttpExchange exchange) throws IOException {
        clientPorts.add(exchange.getRemoteAddress().getPort());
        requests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
        cookies.addAll(exchange.getRequestHeaders().getOrDefault("Cookie", List.of()));
        exchange.getRequestBody().readAllBytes();
        switch (exchange.getRequestURI().getPath()) {
            case "/concurrent" -> {
                concurrentRequests.countDown();
                exchange.sendResponseHeaders(await(concurrentRequests) ? 201 : 503, -1);
            }
            case "/hang" -> await(hangingReleased);
            case "/after-slow-lookup" -> exchange.sendResponseHeaders(await(slowLookupStarted) ? 201 : 503, -1);
            case "/redirect" -> {
                exchange.getResponseHeaders().add("Location", "/internal");
                exchange.sendResponseHeaders(303, -1);
            }
            case "/cookie" -> {
                exchange.getResponseHeaders().add("Set-Cookie", "session=first; Path=/");
                exchange.sendResponseHeaders(201, -1);
            }
            default -> exchange.sendResponseHeaders(201, -1);
        }
        exchange.close();
    }

    private Void respondOnceAndClose(ServerSocket closingServer, AtomicInteger accepted) throws IOException {
        while (!closingServer.isClosed()) {
            try (Socket socket = closingServer.accept()) {
                accepted.incrementAndGet();
                readRequest(socket.getInputStream());
                socket.getOutputStream().write(
                    "HTTP/1.1 201 Created\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII)
                );
            }
        }
        return null;
    }

    private void readRequest(InputStream input) throws IOException {
        StringBuilder headers = new StringBuilder();
        while (headers.indexOf("\r\n\r\n") < 0) {
            headers.append((char) input.read());
        }
        String lengthHeader = headers.toString().lines()
            .filter(line -> line.toLowerCase().startsWith("content-length:"))
            .findFirst()
            .orElseThrow();
        input.readNBytes(Integer.parseInt(lengthHeader.substring(lengthHeader.indexOf(':') + 1).trim()));
    }

    private void awaitUninterruptibly(CountDownLatch latch) {
        boolean released = false;
        while (!released) {
            try {
                latch.await();
                released = true;
            } catch (InterruptedException exception) {
                // 조회가 끝날 때까지 기다린다.
            }
        }
    }

    private boolean await(CountDownLatch latch) {
        try {
            return latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static final class OutOfMemoryCallback implements FutureCallback<HttpResponse> {

        @Override
        public void completed(HttpResponse response) {
            // 처리되지 않은 오류를 테스트 실행기가 받으면 테스트 프로세스가 끝나므로 이 스레드에서만 무시한다.
            Thread.currentThread().setUncaughtExceptionHandler((thread, error) -> { });
            throw new OutOfMemoryError("I/O 스레드 메모리 부족");
        }

        @Override
        public void failed(Exception exception) {
            // 응답을 받은 경우만 쓴다.
        }

        @Override
        public void cancelled() {
            // 응답을 받은 경우만 쓴다.
        }
    }
}
