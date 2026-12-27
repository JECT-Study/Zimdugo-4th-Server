package com.zimdugo.locker.infrastructure.realtime;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zimdugo.core.exception.BusinessException;
import com.zimdugo.core.exception.ErrorCode;
import com.zimdugo.locker.domain.realtime.LockerRealtimeAvailabilityProvider;
import com.zimdugo.locker.domain.realtime.LockerRealtimeAvailabilitySnapshot;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.retry.RetryException;
import org.springframework.core.retry.RetryPolicy;
import org.springframework.core.retry.RetryTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

@Slf4j
public class SeoulMetroLockerAvailabilityClient implements LockerRealtimeAvailabilityProvider {

    private static final int PAGE_SIZE = 1000;
    private static final int MAX_TOTAL_COUNT = 10_000;
    private static final int BODY_BUFFER_SIZE = 8192;
    private static final int EXTERNAL_LOCKER_ID_MAX_LENGTH = 100;
    private static final int MAX_LOGGED_INVALID_ITEMS = 5;
    private static final String SUCCESS_RESULT_CODE = "00";
    private static final Pattern PORTAL_RESULT_CODE = Pattern.compile("\\d{2}");
    private static final Pattern SEOUL_RESULT_CODE = Pattern.compile("(?:INFO|ERROR)-\\d{3}");
    /*
     * 잠시 뒤 다시 부르면 나아질 수 있는 결과 코드. 인증키, 요청 값, 호출 한도 오류는 넣지 않는다.
     * ERROR-xxx는 서울 열린데이터광장, 두 자리 숫자는 공공데이터포털의 결과 코드다.
     */
    private static final Set<String> TRANSIENT_RESULT_CODES = Set.of(
        "ERROR-500", "ERROR-600", "ERROR-601", "01", "05", "23"
    );
    /*
     * 5분마다 도는 작업이 스케줄러 스레드를 오래 잡지 않도록 한 회차의 시간을 함께 제한한다.
     * 제한 시간 직전에 시작한 호출이 연결(1.5초)과 읽기(15초) 제한을 모두 쓰면 한 회차는 약 46.5초다.
     * 응답 없이 끊긴 연결은 JDK가 한 번 더 부르므로 그때는 약 63초까지 늘 수 있다.
     */
    private static final RetrySettings DEFAULT_RETRY_SETTINGS = new RetrySettings(
        2, Duration.ofSeconds(1), Duration.ofSeconds(30)
    );

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final String apiKey;
    private final int pageSize;
    private final RetrySettings retrySettings;

    public SeoulMetroLockerAvailabilityClient(RestClient restClient, ObjectMapper objectMapper, String apiKey) {
        this(restClient, objectMapper, apiKey, PAGE_SIZE);
    }

    SeoulMetroLockerAvailabilityClient(
        RestClient restClient,
        ObjectMapper objectMapper,
        String apiKey,
        int pageSize
    ) {
        this(restClient, objectMapper, apiKey, pageSize, DEFAULT_RETRY_SETTINGS);
    }

    SeoulMetroLockerAvailabilityClient(
        RestClient restClient,
        ObjectMapper objectMapper,
        String apiKey,
        int pageSize,
        RetrySettings retrySettings
    ) {
        this.restClient = restClient;
        this.objectMapper = objectMapper.copy()
            .enable(JsonReadFeature.ALLOW_UNESCAPED_CONTROL_CHARS.mappedFeature());
        this.apiKey = apiKey;
        this.pageSize = pageSize;
        this.retrySettings = retrySettings;
    }

    public List<LockerRealtimeAvailabilitySnapshot> fetchAll() {
        long deadline = System.nanoTime() + retrySettings.timeLimit().toNanos();
        List<LockerRealtimeAvailabilitySnapshot> lockers = new ArrayList<>();
        List<String> invalidItems = new ArrayList<>();
        Set<String> externalLockerIds = new HashSet<>();
        int startIndex = 1;
        Integer totalCount = null;
        do {
            AvailabilityPage page = fetchPageWithRetry(startIndex, deadline);
            totalCount = validatePage(page, startIndex, totalCount);
            page.lockers().forEach(locker -> validateUniqueExternalLockerId(externalLockerIds, locker));
            lockers.addAll(page.lockers());
            invalidItems.addAll(page.invalidItems());
            startIndex += pageSize;
        } while (startIndex <= totalCount);
        if (lockers.size() + invalidItems.size() != totalCount) {
            throw externalApiError();
        }
        checkInvalidItems(invalidItems, totalCount);
        return lockers;
    }

    /** 절반을 넘게 잘못됐으면 응답 형식이 바뀐 것으로 보고, 나머지 값도 믿지 않고 회차를 거부한다. */
    private void checkInvalidItems(List<String> invalidItems, int totalCount) {
        if (invalidItems.isEmpty()) {
            return;
        }
        boolean rejected = invalidItems.size() > totalCount / 2;
        log.warn("서울교통공사 보관함 중 값이 잘못된 건이 있습니다. invalidCount={}, totalCount={}, rejected={}, samples={}",
            invalidItems.size(), totalCount, rejected,
            invalidItems.subList(0, Math.min(invalidItems.size(), MAX_LOGGED_INVALID_ITEMS)));
        if (rejected) {
            throw externalApiError();
        }
    }

    private AvailabilityPage fetchPageWithRetry(int startIndex, long deadline) {
        Duration remaining = Duration.ofNanos(deadline - System.nanoTime());
        if (Thread.currentThread().isInterrupted() || remaining.toMillis() <= 0) {
            log.warn("서울교통공사 보관함 실시간 상태 조회를 중단했습니다. startIndex={}, remainingMillis={}",
                startIndex, remaining.toMillis());
            throw externalApiError();
        }
        RetryPolicy retryPolicy = RetryPolicy.builder()
            .maxRetries(retrySettings.maxRetries())
            .delay(retrySettings.initialDelay())
            .jitter(retrySettings.initialDelay().dividedBy(2))
            .multiplier(2)
            .timeout(remaining)
            .predicate(this::isTransient)
            .build();
        try {
            return new RetryTemplate(retryPolicy).execute(() -> fetchPage(startIndex, deadline));
        } catch (RetryException exception) {
            // 원본 예외의 메시지에는 인증키가 든 주소가 있으므로 종류만 남긴다.
            log.warn("서울교통공사 보관함 실시간 상태 조회에 실패했습니다. reason={}, startIndex={}, attempts={}",
                reason(exception.getCause()), startIndex, exception.getRetryCount() + 1);
            throw externalApiError();
        }
    }

    private boolean isTransient(Throwable failure) {
        return failure instanceof ResourceAccessException
            || failure instanceof ProviderErrorException providerError && providerError.isTransient;
    }

    private boolean isTransient(HttpStatusCode status) {
        return status.is5xxServerError()
            || status.isSameCodeAs(HttpStatus.REQUEST_TIMEOUT)
            || status.isSameCodeAs(HttpStatus.TOO_MANY_REQUESTS);
    }

    private String reason(Throwable failure) {
        return failure instanceof ProviderErrorException providerError
            ? providerError.getMessage()
            : failure.getClass().getSimpleName();
    }

    private AvailabilityPage fetchPage(int startIndex, long deadline) throws IOException {
        int endIndex = startIndex + pageSize - 1;
        String responseBody = restClient.get()
            .uri("/{apiKey}/json/getFcLckr/{startIndex}/{endIndex}/", apiKey, startIndex, endIndex)
            .exchange((request, response) -> readBody(response, deadline));
        if (responseBody == null || responseBody.isBlank()) {
            throw externalApiError();
        }
        JsonNode response = parse(responseBody);
        validateSuccess(response, responseBody);

        JsonNode body = response.path("response").path("body");
        JsonNode items = body.path("items").path("item");
        if (!items.isArray()) {
            throw externalApiError();
        }
        List<LockerRealtimeAvailabilitySnapshot> lockers = new ArrayList<>();
        List<String> invalidItems = new ArrayList<>();
        for (int index = 0; index < items.size(); index++) {
            JsonNode item = items.get(index);
            if (isValid(item)) {
                lockers.add(toSnapshot(item));
            } else {
                invalidItems.add(describe(item, startIndex + index));
            }
        }
        return new AvailabilityPage(lockers, invalidItems, requiredTotalCount(body));
    }

    /*
     * 읽기 제한은 한 번 읽을 때마다 새로 재므로, 조금씩 보내는 응답은 회차 제한 시간으로 끊는다.
     * 응답을 닫을 때 남은 본문을 끝까지 읽지 않도록 본문을 여기서 먼저 닫는다.
     */
    private String readBody(ClientHttpResponse response, long deadline) throws IOException {
        HttpStatusCode status = response.getStatusCode();
        try (InputStream body = response.getBody()) {
            if (status.isError()) {
                throw new ProviderErrorException("HTTP " + status.value(), isTransient(status));
            }
            ByteArrayOutputStream content = new ByteArrayOutputStream();
            byte[] buffer = new byte[BODY_BUFFER_SIZE];
            int length = 0;
            while (length != -1) {
                content.write(buffer, 0, length);
                if (System.nanoTime() - deadline >= 0) {
                    throw new SocketTimeoutException("Response body exceeded the time limit");
                }
                length = body.read(buffer);
            }
            MediaType contentType = response.getHeaders().getContentType();
            Charset charset = contentType == null ? null : contentType.getCharset();
            return content.toString(charset == null ? StandardCharsets.UTF_8 : charset);
        }
    }

    private JsonNode parse(String responseBody) throws IOException {
        try {
            return objectMapper.readTree(responseBody);
        } catch (JsonProcessingException exception) {
            // 요청 형식과 상관없이 오류를 XML로 돌려주는 경우에도 결과 코드로 판단한다.
            String resultCode = seoulResultCode(responseBody);
            if (resultCode == null) {
                throw exception;
            }
            throw resultCodeError(resultCode);
        }
    }

    private int validatePage(AvailabilityPage page, int startIndex, Integer expectedTotalCount) {
        int totalCount = page.totalCount();
        if (totalCount > MAX_TOTAL_COUNT || expectedTotalCount != null && totalCount != expectedTotalCount) {
            throw externalApiError();
        }
        int remainingCount = Math.max(0, totalCount - startIndex + 1);
        int expectedPageSize = Math.min(pageSize, remainingCount);
        if (page.itemCount() != expectedPageSize) {
            throw externalApiError();
        }
        return totalCount;
    }

    private void validateUniqueExternalLockerId(
        Set<String> externalLockerIds,
        LockerRealtimeAvailabilitySnapshot locker
    ) {
        if (!externalLockerIds.add(locker.externalLockerId())) {
            throw externalApiError();
        }
    }

    private void validateSuccess(JsonNode response, String responseBody) {
        String resultCode = response.path("response").path("header").path("resultCode").asText();
        if (SUCCESS_RESULT_CODE.equals(resultCode)) {
            return;
        }
        if (!PORTAL_RESULT_CODE.matcher(resultCode).matches()) {
            resultCode = seoulResultCode(responseBody);
        }
        throw resultCodeError(resultCode == null ? "UNKNOWN" : resultCode);
    }

    private ProviderErrorException resultCodeError(String resultCode) {
        return new ProviderErrorException(resultCode, TRANSIENT_RESULT_CODES.contains(resultCode));
    }

    private String seoulResultCode(String responseBody) {
        Matcher matcher = SEOUL_RESULT_CODE.matcher(responseBody);
        return matcher.find() ? matcher.group() : null;
    }

    private boolean isValid(JsonNode item) {
        return isExternalLockerId(item.path("lckrDtlId"))
            && isCount(item.path("usePsbltySmttypeLckrCnt"))
            && isCount(item.path("usePsbltyMdtypeLckrCnt"))
            && isCount(item.path("usePsbltyLrtypeLckrCnt"));
    }

    private LockerRealtimeAvailabilitySnapshot toSnapshot(JsonNode item) {
        return new LockerRealtimeAvailabilitySnapshot(
            item.path("lckrDtlId").textValue(),
            item.path("usePsbltySmttypeLckrCnt").intValue(),
            item.path("usePsbltyMdtypeLckrCnt").intValue(),
            item.path("usePsbltyLrtypeLckrCnt").intValue()
        );
    }

    /** 식별자를 쓸 수 없으면 전체 목록에서 몇 번째 건인지로 나타낸다. */
    private String describe(JsonNode item, int position) {
        JsonNode externalLockerId = item.path("lckrDtlId");
        return isExternalLockerId(externalLockerId) ? externalLockerId.textValue() : "#" + position;
    }

    /** 제어 문자(NUL)가 든 식별자는 PostgreSQL이 거부해 회차 전체 저장이 실패하므로 받지 않는다. */
    private boolean isExternalLockerId(JsonNode value) {
        return value.isTextual()
            && !value.textValue().isBlank()
            && value.textValue().length() <= EXTERNAL_LOCKER_ID_MAX_LENGTH
            && value.textValue().chars().noneMatch(Character::isISOControl);
    }

    private boolean isCount(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToInt() && value.intValue() >= 0;
    }

    private int requiredTotalCount(JsonNode body) {
        JsonNode value = body.path("totalCount");
        if (!isCount(value)) {
            throw externalApiError();
        }
        return value.intValue();
    }

    private BusinessException externalApiError() {
        return new BusinessException(ErrorCode.EXTERNAL_API_ERROR);
    }

    private record AvailabilityPage(
        List<LockerRealtimeAvailabilitySnapshot> lockers,
        List<String> invalidItems,
        int totalCount
    ) {
        private int itemCount() {
            return lockers.size() + invalidItems.size();
        }
    }

    record RetrySettings(int maxRetries, Duration initialDelay, Duration timeLimit) {
    }

    private static final class ProviderErrorException extends RuntimeException {

        private final boolean isTransient;

        private ProviderErrorException(String reason, boolean isTransient) {
            super(reason);
            this.isTransient = isTransient;
        }
    }
}
