package com.zimdugo.locker.infrastructure.realtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zimdugo.core.exception.BusinessException;
import com.zimdugo.core.exception.ErrorCode;
import com.zimdugo.locker.domain.realtime.LockerRealtimeAvailabilitySnapshot;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class SeoulMetroLockerAvailabilityClientTest {

    private RestClient.Builder restClientBuilder;
    private MockRestServiceServer server;

    @BeforeEach
    void setUp() {
        restClientBuilder = RestClient.builder().baseUrl("https://openapi.seoul.go.kr:8088");
        server = MockRestServiceServer.bindTo(restClientBuilder).build();
    }

    @Test
    void readsLockerAvailabilityFromCurrentSeoulOpenApiResponse() {
        server.expect(request -> assertThat(request.getURI().getPath())
                .isEqualTo("/test-key/json/getFcLckr/1/1000/"))
            .andRespond(withSuccess(responseJson(), MediaType.APPLICATION_JSON));

        List<LockerRealtimeAvailabilitySnapshot> lockers = client().fetchAll();

        assertThat(lockers).containsExactly(new LockerRealtimeAvailabilitySnapshot(
            "TL124_DETAIL", 12, 2, 0
        ));
        server.verify();
    }

    @Test
    void readsAvailabilityWhenProviderResponseContainsUnescapedLineBreak() {
        server.expect(request -> assertThat(request.getURI().getPath())
                .isEqualTo("/test-key/json/getFcLckr/1/1000/"))
            .andRespond(withSuccess("""
                {
                  "response": {
                    "header": {"resultCode": "00", "resultMsg": "NORMAL_CODE"},
                    "body": {
                      "items": {
                        "item": [{
                          "lckrDtlId": "TL124_DETAIL",
                          "lckrLoc": "지하 1층
                개찰구 앞",
                          "usePsbltySmttypeLckrCnt": 12,
                          "usePsbltyMdtypeLckrCnt": 2,
                          "usePsbltyLrtypeLckrCnt": 0
                        }]
                      },
                      "totalCount": 1
                    }
                  }
                }
                """, MediaType.APPLICATION_JSON));

        assertThat(client().fetchAll()).containsExactly(new LockerRealtimeAvailabilitySnapshot(
            "TL124_DETAIL", 12, 2, 0
        ));
        server.verify();
    }

    @Test
    void rejectsProviderErrorResponse() {
        server.expect(request -> assertThat(request.getURI().getPath())
                .isEqualTo("/test-key/json/getFcLckr/1/1000/"))
            .andRespond(withSuccess("""
                {
                  "response": {
                    "header": {"resultCode": "ERROR", "resultMsg": "INVALID_REQUEST"}
                  }
                }
                """, MediaType.APPLICATION_JSON));

        assertThatThrownBy(client()::fetchAll)
            .isInstanceOfSatisfying(BusinessException.class, exception ->
                assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.EXTERNAL_API_ERROR));
        server.verify();
    }

    @Test
    void rejectsMalformedAvailabilityCount() {
        server.expect(request -> assertThat(request.getURI().getPath())
                .isEqualTo("/test-key/json/getFcLckr/1/1000/"))
            .andRespond(withSuccess("""
                {
                  "response": {
                    "header": {"resultCode": "00", "resultMsg": "NORMAL_CODE"},
                    "body": {
                      "items": {
                        "item": [{
                          "lckrDtlId": "TL124_DETAIL",
                          "usePsbltySmttypeLckrCnt": "unknown",
                          "usePsbltyMdtypeLckrCnt": 2,
                          "usePsbltyLrtypeLckrCnt": 0
                        }]
                      },
                      "totalCount": 1
                    }
                  }
                }
                """, MediaType.APPLICATION_JSON));

        assertThatThrownBy(client()::fetchAll)
            .isInstanceOfSatisfying(BusinessException.class, exception ->
                assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.EXTERNAL_API_ERROR));
        server.verify();
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"lckrDtlId\":\"TL2\",\"usePsbltySmttypeLckrCnt\":\"unknown\","
            + "\"usePsbltyMdtypeLckrCnt\":2,\"usePsbltyLrtypeLckrCnt\":0}",
        "{\"lckrDtlId\":\"TL2\",\"usePsbltySmttypeLckrCnt\":-1,"
            + "\"usePsbltyMdtypeLckrCnt\":2,\"usePsbltyLrtypeLckrCnt\":0}",
        "{\"lckrDtlId\":\"TL2\",\"usePsbltySmttypeLckrCnt\":1,\"usePsbltyMdtypeLckrCnt\":null}",
        "{\"lckrDtlId\":\" \",\"usePsbltySmttypeLckrCnt\":1,"
            + "\"usePsbltyMdtypeLckrCnt\":2,\"usePsbltyLrtypeLckrCnt\":0}",
        "{\"lckrDtlId\":\"TL\\u00002\",\"usePsbltySmttypeLckrCnt\":1,"
            + "\"usePsbltyMdtypeLckrCnt\":2,\"usePsbltyLrtypeLckrCnt\":0}"
    })
    @DisplayName("값이 잘못된 보관함만 빼고 나머지를 돌려준다")
    void skipsOnlyInvalidLocker(String invalidItem) {
        respondItems(List.of(itemJson("TL1"), invalidItem, itemJson("TL3")), 3);

        assertThat(client().fetchAll()).containsExactly(
            new LockerRealtimeAvailabilitySnapshot("TL1", 1, 2, 3),
            new LockerRealtimeAvailabilitySnapshot("TL3", 1, 2, 3)
        );
        server.verify();
    }

    @Test
    @DisplayName("잘못된 건은 개수와 식별자 다섯 개까지만 로그 한 줄로 남긴다")
    void logsInvalidLockersOnce() {
        List<String> items = new ArrayList<>();
        IntStream.rangeClosed(1, 7).forEach(number -> items.add(itemJson("TL" + number)));
        IntStream.rangeClosed(1, 6).forEach(number -> items.add("{\"lckrDtlId\":\"BAD" + number + "\"}"));
        items.add("{}");
        respondItems(items, 14);

        List<ILoggingEvent> events = captureLogs(() -> assertThat(client().fetchAll()).hasSize(7));

        assertThat(events).singleElement().satisfies(event -> assertThat(event.getFormattedMessage())
            .contains("invalidCount=7", "totalCount=14", "rejected=false", "[BAD1, BAD2, BAD3, BAD4, BAD5]")
            .doesNotContain("BAD6"));
    }

    @Test
    @DisplayName("식별자가 없는 건은 몇 번째 건인지 로그에 남긴다")
    void logsPositionWhenIdentifierIsMissing() {
        respondItems(List.of(itemJson("TL1"), "{}"), 2);

        List<ILoggingEvent> events = captureLogs(() -> assertThat(client().fetchAll()).hasSize(1));

        assertThat(events).singleElement()
            .satisfies(event -> assertThat(event.getFormattedMessage()).contains("samples=[#2]"));
    }

    @Test
    @DisplayName("절반을 넘게 잘못되면 회차를 거부한다")
    void rejectsWhenMostLockersAreInvalid() {
        respondItems(List.of(itemJson("TL1"), "{}", "{}"), 3);

        assertExternalApiError(client());
    }

    @Test
    @DisplayName("잘못된 건이 있어도 전체 개수가 모자라면 회차를 거부한다")
    void rejectsIncompletePageEvenWithInvalidLocker() {
        respondItems(List.of(itemJson("TL1"), itemJson("TL2"), "{}"), 4);

        assertExternalApiError(client());
    }

    @Test
    void readsEveryPageReportedByTheProvider() {
        server.expect(request -> assertThat(request.getURI().getPath())
                .isEqualTo("/test-key/json/getFcLckr/1/1/"))
            .andRespond(withSuccess(pageResponseJson("TL1", 1, 2, 3, 2), MediaType.APPLICATION_JSON));
        server.expect(request -> assertThat(request.getURI().getPath())
                .isEqualTo("/test-key/json/getFcLckr/2/2/"))
            .andRespond(withSuccess(pageResponseJson("TL2", 4, 5, 6, 2), MediaType.APPLICATION_JSON));

        assertThat(client(1).fetchAll()).containsExactly(
            new LockerRealtimeAvailabilitySnapshot("TL1", 1, 2, 3),
            new LockerRealtimeAvailabilitySnapshot("TL2", 4, 5, 6)
        );
        server.verify();
    }

    @Test
    void rejectsIncompletePage() {
        server.expect(request -> assertThat(request.getURI().getPath())
                .isEqualTo("/test-key/json/getFcLckr/1/2/"))
            .andRespond(withSuccess(pageResponseJson("TL1", 1, 2, 3, 3), MediaType.APPLICATION_JSON));

        assertExternalApiError(client(2));
        server.verify();
    }

    @Test
    void rejectsDuplicateLockerIdAcrossPages() {
        server.expect(request -> assertThat(request.getURI().getPath())
                .isEqualTo("/test-key/json/getFcLckr/1/1/"))
            .andRespond(withSuccess(pageResponseJson("TL1", 1, 2, 3, 2), MediaType.APPLICATION_JSON));
        server.expect(request -> assertThat(request.getURI().getPath())
                .isEqualTo("/test-key/json/getFcLckr/2/2/"))
            .andRespond(withSuccess(pageResponseJson("TL1", 4, 5, 6, 2), MediaType.APPLICATION_JSON));

        assertExternalApiError(client(1));
        server.verify();
    }

    @Test
    void doesNotRetainApiKeyInTransportFailure() {
        server.expect(request -> assertThat(request.getURI().getPath())
                .isEqualTo("/secret-test-key/json/getFcLckr/1/1000/"))
            .andRespond(withStatus(HttpStatus.NOT_FOUND));
        SeoulMetroLockerAvailabilityClient client = client("secret-test-key");

        List<ILoggingEvent> events = captureLogs(() -> assertThatThrownBy(client::fetchAll)
            .isInstanceOfSatisfying(BusinessException.class, exception -> {
                assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.EXTERNAL_API_ERROR);
                assertThat(exception.getCause()).isNull();
                assertThat(exception).hasMessageNotContaining("secret-test-key");
            }));

        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.getLevel()).isEqualTo(Level.WARN);
            assertThat(event.getFormattedMessage())
                .contains("reason=HTTP 404", "attempts=1")
                .doesNotContain("secret-test-key");
            assertThat(event.getThrowableProxy()).isNull();
        });
        server.verify();
    }

    private List<ILoggingEvent> captureLogs(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(SeoulMetroLockerAvailabilityClient.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
            return appender.list;
        } finally {
            logger.detachAppender(appender);
        }
    }

    private void respondItems(List<String> items, int totalCount) {
        server.expect(request -> assertThat(request.getURI().getPath())
                .isEqualTo("/test-key/json/getFcLckr/1/1000/"))
            .andRespond(withSuccess("""
                {"response": {"header": {"resultCode": "00"}, "body": {
                  "items": {"item": [%s]}, "totalCount": %d
                }}}
                """.formatted(String.join(",", items), totalCount), MediaType.APPLICATION_JSON));
    }

    private String itemJson(String externalLockerId) {
        return """
            {"lckrDtlId": "%s", "usePsbltySmttypeLckrCnt": 1,
             "usePsbltyMdtypeLckrCnt": 2, "usePsbltyLrtypeLckrCnt": 3}
            """.formatted(externalLockerId);
    }

    private String responseJson() {
        return """
            {
              "response": {
                "header": {"resultCode": "00", "resultMsg": "NORMAL_CODE"},
                "body": {
                  "items": {
                    "item": [{
                      "lckrDtlId": "TL124_DETAIL",
                      "usePsbltySmttypeLckrCnt": 12,
                      "usePsbltyMdtypeLckrCnt": 2,
                      "usePsbltyLrtypeLckrCnt": 0
                    }]
                  },
                  "totalCount": 1
                }
              }
            }
            """;
    }

    private String pageResponseJson(
        String externalLockerId,
        int smallAvailableCount,
        int mediumAvailableCount,
        int largeAvailableCount,
        int totalCount
    ) {
        return """
            {
              "response": {
                "header": {"resultCode": "00", "resultMsg": "NORMAL_CODE"},
                "body": {
                  "items": {
                    "item": [{
                      "lckrDtlId": "%s",
                      "usePsbltySmttypeLckrCnt": %d,
                      "usePsbltyMdtypeLckrCnt": %d,
                      "usePsbltyLrtypeLckrCnt": %d
                    }]
                  },
                  "totalCount": %d
                }
              }
            }
            """.formatted(
                externalLockerId,
                smallAvailableCount,
                mediumAvailableCount,
                largeAvailableCount,
                totalCount
            );
    }

    private void assertExternalApiError(SeoulMetroLockerAvailabilityClient client) {
        assertThatThrownBy(client::fetchAll)
            .isInstanceOfSatisfying(BusinessException.class, exception ->
                assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.EXTERNAL_API_ERROR));
    }

    private SeoulMetroLockerAvailabilityClient client() {
        return client("test-key");
    }

    private SeoulMetroLockerAvailabilityClient client(String apiKey) {
        return new SeoulMetroLockerAvailabilityClient(
            restClientBuilder.build(), new ObjectMapper(), apiKey
        );
    }

    private SeoulMetroLockerAvailabilityClient client(int pageSize) {
        return new SeoulMetroLockerAvailabilityClient(
            restClientBuilder.build(), new ObjectMapper(), "test-key", pageSize
        );
    }
}
