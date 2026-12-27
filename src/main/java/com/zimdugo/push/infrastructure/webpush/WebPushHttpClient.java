package com.zimdugo.push.infrastructure.webpush;

import com.zimdugo.push.config.PushReminderDispatchProperties;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.HttpResponse;
import org.apache.http.client.config.RequestConfig;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.conn.DnsResolver;
import org.apache.http.impl.client.DefaultConnectionKeepAliveStrategy;
import org.apache.http.impl.nio.client.CloseableHttpAsyncClient;
import org.apache.http.impl.nio.client.HttpAsyncClients;
import org.apache.http.impl.nio.conn.PoolingNHttpClientConnectionManager;
import org.apache.http.impl.nio.reactor.DefaultConnectingIOReactor;
import org.apache.http.nio.reactor.IOReactorException;
import org.apache.http.protocol.HttpContext;

/**
 * 모든 웹 푸시 발송이 함께 쓰는 HTTP 클라이언트.
 */
@Slf4j
public class WebPushHttpClient implements AutoCloseable {

    private static final long MAXIMUM_IDLE_MILLIS = 30_000L;

    private final PushReminderDispatchProperties properties;
    private final DnsResolver dnsResolver;
    private final ExecutorService lookupExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final Map<String, InetAddress[]> resolvedAddresses = new ConcurrentHashMap<>();
    private CloseableHttpAsyncClient client;

    WebPushHttpClient(PushReminderDispatchProperties properties, DnsResolver dnsResolver) {
        this.properties = properties;
        this.dnsResolver = dnsResolver;
        this.client = startClient();
    }

    /**
     * 요청을 보내고 응답 상태 코드를 반환한다. 주소 조회와 응답 대기를 합쳐 발송 제한 시간 안에 끝낸다.
     */
    public int execute(HttpPost request) throws InterruptedException, ExecutionException, TimeoutException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(properties.getDeliveryTimeoutMillis());
        String host = request.getURI().getHost();
        // 연결 풀은 잠금을 쥔 채 주소를 조회해 다른 발송의 응답 처리까지 막으므로, 요청을 넘기기 전에 조회를 끝낸다.
        resolvedAddresses.put(host, await(lookupExecutor.submit(() -> dnsResolver.resolve(host)), deadline));
        return await(runningClient().execute(request, null), deadline).getStatusLine().getStatusCode();
    }

    @Override
    public void close() throws IOException {
        // 조회 실행기를 먼저 닫아, 이 뒤로는 클라이언트를 다시 만들지 않게 한다.
        lookupExecutor.shutdownNow();
        runningClient().close();
    }

    private <T> T await(Future<T> future, long deadline)
        throws InterruptedException, ExecutionException, TimeoutException {
        try {
            return future.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException | TimeoutException exception) {
            future.cancel(true);
            throw exception;
        }
    }

    private synchronized CloseableHttpAsyncClient runningClient() {
        // I/O 스레드가 메모리 부족 같은 오류로 끝난 클라이언트는 다시 시작할 수 없어, 그대로 두면 재시작 전까지 모든 발송이 실패한다.
        if (!client.isRunning() && !lookupExecutor.isShutdown()) {
            log.error("웹 푸시 HTTP 클라이언트가 멈춰 있어 새로 만듭니다.");
            client = startClient();
        }
        return client;
    }

    private CloseableHttpAsyncClient startClient() {
        CloseableHttpAsyncClient newClient = HttpAsyncClients.custom()
            .setConnectionManager(connectionManager())
            .setKeepAliveStrategy(this::keepAliveMillis)
            .setDefaultRequestConfig(RequestConfig.custom()
                .setConnectTimeout(Math.toIntExact(properties.getDeliveryTimeoutMillis()))
                // 검증한 푸시 서비스 주소 밖으로 요청이 나가지 않도록 리다이렉트를 따라가지 않는다.
                .setRedirectsEnabled(false)
                .build())
            // 클라이언트를 공유하므로 한 구독의 응답 쿠키가 다른 구독의 요청에 실리지 않게 한다.
            .disableCookieManagement()
            .build();
        newClient.start();
        return newClient;
    }

    private PoolingNHttpClientConnectionManager connectionManager() {
        DnsResolver resolvedAddressLookup = this::findResolvedAddresses;
        try {
            PoolingNHttpClientConnectionManager connectionManager = new PoolingNHttpClientConnectionManager(
                new DefaultConnectingIOReactor(), null, resolvedAddressLookup
            );
            // 연결 풀 기본값(호스트별 2개)이 동시 발송을 막지 않도록 상한을 동시 발송 수와 맞춘다.
            connectionManager.setMaxTotal(properties.getMaximumConcurrentDeliveries());
            connectionManager.setDefaultMaxPerRoute(properties.getMaximumConcurrentDeliveries());
            return connectionManager;
        } catch (IOReactorException exception) {
            throw new IllegalStateException("웹 푸시 HTTP 클라이언트를 만들 수 없습니다.", exception);
        }
    }

    private InetAddress[] findResolvedAddresses(String host) throws UnknownHostException {
        InetAddress[] addresses = resolvedAddresses.get(host);
        if (addresses == null) {
            throw new UnknownHostException(host);
        }
        return addresses;
    }

    /**
     * 오래 쉰 연결은 중간 장비가 알리지 않고 끊었을 수 있으므로 다시 쓰지 않는다.
     */
    private long keepAliveMillis(HttpResponse response, HttpContext context) {
        long serverHint = DefaultConnectionKeepAliveStrategy.INSTANCE.getKeepAliveDuration(response, context);
        return serverHint > 0 ? Math.min(serverHint, MAXIMUM_IDLE_MILLIS) : MAXIMUM_IDLE_MILLIS;
    }
}
