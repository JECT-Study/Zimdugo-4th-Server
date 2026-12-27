package com.zimdugo.locker.infrastructure.search;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 애플리케이션과 Elasticsearch 사이에서 요청을 그대로 넘기는 시험용 프록시.
 * 색인 저장(_bulk) 직전에 끼어들어, 구현을 바꾸지 않고 저장 실패나 동시 변경 순간을 정확히 재현한다.
 */
class ElasticsearchProxy implements AutoCloseable {

    private static final Set<String> SKIPPED_HEADERS =
        Set.of("host", "connection", "content-length", "transfer-encoding", "upgrade", "expect");

    private final AtomicReference<BulkHook> nextBulkHook = new AtomicReference<>();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final HttpServer server;
    private volatile String target;
    private volatile boolean down;
    private volatile boolean loseAliasResponse;

    ElasticsearchProxy() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
    }

    void forwardTo(String target) {
        this.target = target;
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** 다음 _bulk 요청 하나를 Elasticsearch로 넘기기 직전에 실행한다. 예외를 던지면 그 요청은 실패한다. */
    void beforeNextBulk(BulkHook hook) {
        nextBulkHook.set(hook);
    }

    void setDown(boolean down) {
        this.down = down;
    }

    /** 다음 alias 전환 요청은 Elasticsearch에서 처리되지만 응답은 실패한다. */
    void loseNextAliasResponse() {
        loseAliasResponse = true;
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            byte[] body = exchange.getRequestBody().readAllBytes();
            if (down) {
                exchange.sendResponseHeaders(503, -1);
                return;
            }
            if (exchange.getRequestURI().getPath().endsWith("_bulk")) {
                BulkHook hook = nextBulkHook.getAndSet(null);
                if (hook != null) {
                    hook.run();
                }
            }
            forward(exchange, body);
        } catch (Exception exception) {
            throw new IOException(exception);
        }
    }

    private void forward(HttpExchange exchange, byte[] body) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(target + exchange.getRequestURI()))
            .method(exchange.getRequestMethod(), HttpRequest.BodyPublishers.ofByteArray(body));
        exchange.getRequestHeaders().forEach((name, values) -> {
            if (!SKIPPED_HEADERS.contains(name.toLowerCase())) {
                values.forEach(value -> request.header(name, value));
            }
        });
        HttpResponse<byte[]> response = client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        response.headers().map().forEach((name, values) -> {
            if (!SKIPPED_HEADERS.contains(name.toLowerCase())) {
                exchange.getResponseHeaders().put(name, values);
            }
        });
        if (loseAliasResponse && exchange.getRequestURI().getPath().endsWith("_aliases")) {
            loseAliasResponse = false;
            exchange.getResponseHeaders().clear();
            exchange.sendResponseHeaders(503, -1);
            return;
        }
        boolean hasBody = response.body().length > 0;
        exchange.sendResponseHeaders(response.statusCode(), hasBody ? response.body().length : -1);
        if (hasBody) {
            exchange.getResponseBody().write(response.body());
        }
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
        client.close();
    }

    @FunctionalInterface
    interface BulkHook {
        void run() throws Exception;
    }
}
