package com.zimdugo.locker.infrastructure.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;

import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import com.zimdugo.common.i18n.CurrentRequestLanguage;
import com.zimdugo.common.i18n.SearchTextNormalizer;
import com.zimdugo.common.i18n.SupportedLanguage;
import com.zimdugo.common.util.HangulUtils;
import com.zimdugo.locker.domain.search.LockerSearchCandidate;
import com.zimdugo.locker.domain.search.LockerSearchFilter;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.data.elasticsearch.autoconfigure.DataElasticsearchAutoConfiguration;
import org.springframework.boot.elasticsearch.autoconfigure.ElasticsearchClientAutoConfiguration;
import org.springframework.boot.elasticsearch.autoconfigure.ElasticsearchRestClientAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.elasticsearch.core.ElasticsearchOperations;
import org.springframework.data.elasticsearch.client.elc.NativeQuery;
import org.springframework.data.elasticsearch.core.IndexOperations;
import org.springframework.data.elasticsearch.core.geo.GeoPoint;
import org.springframework.data.elasticsearch.core.index.Settings;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 영문 보관함 이름 검색 재현율 측정.
 * 자동완성 색인의 edge_ngram max_gram이 20이던 때와 현재 설정을 같은 질의 세트로 비교한다.
 * 설정마다 자동완성 필드만 쓰던 검색과 현재 검색(자동완성 + 언어별 원본 매칭 필드)을 함께 잰다.
 * 결과는 build/reports/search/locker-search-recall.md 에 기록된다.
 */
@Testcontainers(disabledWithoutDocker = true)
class LockerSearchRecallTest {

    private static final int TOP_K = 10;
    private static final int PREVIOUS_MAX_GRAM = 20;
    private static final String SETTINGS_PATH = "/elasticsearch/locker-suggest-settings.json";
    private static final Pattern MAX_GRAM_PATTERN = Pattern.compile("\"max_gram\"\\s*:\\s*(\\d+)");
    private static final int LONG_KOREAN_PLACE_INDEX = 6;
    private static final double SEOUL_LAT = 37.5665;
    private static final double SEOUL_LNG = 126.9780;

    @Container
    private static final GenericContainer<?> ELASTICSEARCH = new GenericContainer<>(
        new ImageFromDockerfile("zimdugo-elasticsearch-test", false)
            .withDockerfile(Path.of("docker/elasticsearch/Dockerfile")))
        .withEnv("discovery.type", "single-node")
        .withEnv("xpack.security.enabled", "false")
        .withEnv("ES_JAVA_OPTS", "-Xms512m -Xmx512m")
        .withExposedPorts(9200)
        .waitingFor(Wait.forHttp("/_cluster/health").forPort(9200).withStartupTimeout(Duration.ofMinutes(3)));

    /** 한글 이름, 영문 이름 */
    private static final String[][] PLACES = {
        {"서울역", "Seoul Station"},
        {"홍대입구역", "Hongik University Station"},
        {"강남역", "Gangnam Station"},
        {"명동역", "Myeong-dong Station"},
        {"이태원역", "Itaewon Station"},
        {"고속터미널역", "Express Bus Terminal Station"},
        {"동대문역사문화공원역", "Dongdaemun History and Culture Park Station"},
        {"김포공항", "Gimpo International Airport"},
        {"인천공항 제1여객터미널", "Incheon International Airport Terminal 1"},
        {"종합운동장역", "Sports Complex Station"},
        {"롯데월드타워", "Lotte World Tower"},
        {"경복궁역", "Gyeongbokgung Palace Station"},
        {"시청역", "City Hall Station"},
        {"여의도한강공원", "Yeouido Hangang Park"},
        {"서울숲역", "Seoul Forest Station"},
        {"건대입구역", "Konkuk University Station"},
        {"신촌역", "Sinchon Station"},
        {"이대역", "Ewha Womans University Station"},
        {"을지로3가역", "Euljiro 3-ga Station"},
        {"사당역", "Sadang Station"},
        {"용산역", "Yongsan Station"},
        {"청량리역", "Cheongnyangni Station"},
        {"수서역", "Suseo Station"},
        {"광화문광장", "Gwanghwamun Square"},
        {"북촌한옥마을", "Bukchon Hanok Village"},
        {"인사동 문화의 거리", "Insadong Cultural Street"},
        {"남산서울타워", "Namsan Seoul Tower"},
        {"코엑스몰", "COEX Mall"},
        {"삼성역", "Samseong Station"},
        {"선릉역", "Seolleung Station"},
        {"가로수길", "Garosu-gil Street"},
        {"합정역", "Hapjeong Station"},
        {"망원시장", "Mangwon Market"},
        {"디지털미디어시티역", "Digital Media City Station"},
        {"왕십리역", "Wangsimni Station"},
        {"종로3가역", "Jongno 3-ga Station"},
        {"노량진수산시장", "Noryangjin Fish Market"},
        {"월드컵경기장역", "World Cup Stadium Station"},
        {"서울대입구역", "Seoul National University Station"},
        {"강변역", "Gangbyeon Station"},
    };

    private static ElasticsearchOperations template;
    private static LockerSearchCandidateReaderAdapter adapter;
    private static final List<String> REPORT = new ArrayList<>();

    private static void setUp(ElasticsearchOperations operations) {
        template = operations;
        CurrentRequestLanguage language = mock(CurrentRequestLanguage.class);
        given(language.resolve()).willReturn(SupportedLanguage.ENGLISH);
        adapter = new LockerSearchCandidateReaderAdapter(template, language);
    }

    /** 운영 동기화와 같은 방식(설정 파일 + 문서 매핑)으로 색인을 만들되 max_gram만 바꿔 끼운다. */
    private static void recreateIndex(int maxGram) throws IOException {
        IndexOperations indexOps = template.indexOps(LockerSuggestDocument.class);
        if (indexOps.exists()) {
            indexOps.delete();
        }
        String settings = MAX_GRAM_PATTERN.matcher(settingsJson()).replaceFirst("\"max_gram\": " + maxGram);
        indexOps.create(Settings.parse(settings), indexOps.createMapping());

        List<LockerSuggestDocument> documents = new ArrayList<>();
        for (int i = 0; i < PLACES.length; i++) {
            documents.add(document(i + 1L, PLACES[i][0], PLACES[i][1]));
        }
        template.save(documents);
        indexOps.refresh();
    }

    private static String settingsJson() throws IOException {
        try (InputStream in = LockerSearchRecallTest.class.getResourceAsStream(SETTINGS_PATH)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static int configuredMaxGram() throws IOException {
        Matcher matcher = MAX_GRAM_PATTERN.matcher(settingsJson());
        assertThat(matcher.find()).isTrue();
        return Integer.parseInt(matcher.group(1));
    }

    private static void withElasticsearch(TestBody body) {
        new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                ElasticsearchRestClientAutoConfiguration.class,
                ElasticsearchClientAutoConfiguration.class,
                DataElasticsearchAutoConfiguration.class))
            .withPropertyValues("spring.elasticsearch.uris=http://"
                + ELASTICSEARCH.getHost() + ":" + ELASTICSEARCH.getMappedPort(9200))
            .run(context -> {
                setUp(context.getBean(ElasticsearchOperations.class));
                body.run();
            });
    }

    @FunctionalInterface
    private interface TestBody {
        void run() throws IOException;
    }

    @Test
    void 영문_이름_검색_재현율() {
        withElasticsearch(this::measureRecall);
    }

    /**
     * 자모 분해 필드로만 찾을 수 있는 질의(마지막 글자를 받침 없이 입력한 상태)로 확인한다.
     * 분해한 문자열은 분석기를 거친 뒤에도 글자 수보다 길어, max_gram이 20이면 긴 한글 이름에서 조각이 끊긴다.
     */
    @Test
    void 자모_분해_필드는_20자를_넘는_긴_한글_이름도_찾는다() {
        long placeId = LONG_KOREAN_PLACE_INDEX + 1L;
        String typing = PLACES[LONG_KOREAN_PLACE_INDEX][0] + " 물품보과";

        withElasticsearch(() -> {
            recreateIndex(PREVIOUS_MAX_GRAM);
            assertThat(currentSearch(typing)).doesNotContain(placeId);

            recreateIndex(configuredMaxGram());
            assertThat(currentSearch(typing)).contains(placeId);
        });
    }

    private void measureRecall() throws IOException {
        int maxGram = configuredMaxGram();
        Measurement previous = measure(PREVIOUS_MAX_GRAM);
        Measurement current = measure(maxGram);

        REPORT.clear();
        REPORT.add("# 영문 보관함 이름 검색 재현율 (Recall@" + TOP_K + ")");
        REPORT.add("");
        REPORT.add("- 장소 " + PLACES.length + "곳 (한글 이름 + 영문 번역), 질의 유형별로 정답 장소가 상위 " + TOP_K + "건에 포함되는 비율");
        REPORT.add("- 자동완성 색인의 edge_ngram max_gram " + PREVIOUS_MAX_GRAM + "(변경 전)과 "
            + maxGram + "(현재 설정)에서 같은 질의를 실행");
        REPORT.add("");
        REPORT.add(String.format("| 질의 유형 | 질의 수 | max_gram %1$d, 자동완성 필드만 | max_gram %1$d, 현재 검색 "
            + "| max_gram %2$d, 자동완성 필드만 | max_gram %2$d, 현재 검색 |", PREVIOUS_MAX_GRAM, maxGram));
        REPORT.add("| --- | ---: | ---: | ---: | ---: | ---: |");
        for (String type : previous.baselineHitsByType().keySet()) {
            REPORT.add(String.format("| %s | %d | %s | %s | %s | %s |", type, PLACES.length,
                pct(previous.baselineHitsByType().get(type), PLACES.length),
                pct(previous.currentHitsByType().get(type), PLACES.length),
                pct(current.baselineHitsByType().get(type), PLACES.length),
                pct(current.currentHitsByType().get(type), PLACES.length)));
        }
        REPORT.add(String.format("| 합계 | %d | %s | %s | %s | %s |", previous.total(),
            pct(previous.baselineHits(), previous.total()), pct(previous.currentHits(), previous.total()),
            pct(current.baselineHits(), current.total()), pct(current.currentHits(), current.total())));
        REPORT.add("");
        REPORT.add("max_gram " + PREVIOUS_MAX_GRAM + ", 자동완성 필드만 쓸 때 놓친 질의: " + previous.baselineMisses());
        REPORT.add("");
        REPORT.add("max_gram " + PREVIOUS_MAX_GRAM + ", 현재 검색에서 놓친 질의: " + previous.currentMisses());
        REPORT.add("");
        REPORT.add("max_gram " + maxGram + ", 자동완성 필드만 쓸 때 놓친 질의: " + current.baselineMisses());
        REPORT.add("");
        REPORT.add("max_gram " + maxGram + ", 현재 검색에서 놓친 질의: " + current.currentMisses());
        write();

        assertThat(current.currentHits()).isGreaterThanOrEqualTo(previous.currentHits());
        assertThat(current.currentHits()).isEqualTo(current.total());
    }

    private Measurement measure(int maxGram) throws IOException {
        recreateIndex(maxGram);
        Map<String, Function<String, String>> queryTypes = new LinkedHashMap<>();
        queryTypes.put("전체 이름", name -> name);
        queryTypes.put("전체 이름 소문자", name -> name.toLowerCase());
        queryTypes.put("첫 단어", name -> name.split(" ")[0]);
        queryTypes.put("앞 두 단어", name -> {
            String[] words = name.split(" ");
            return String.join(" ", Arrays.copyOf(words, Math.min(2, words.length)));
        });
        queryTypes.put("Station 제외", name -> name.replace(" Station", ""));

        int total = 0;
        Map<String, Integer> baselineHitsByType = new LinkedHashMap<>();
        Map<String, Integer> currentHitsByType = new LinkedHashMap<>();
        List<String> currentMisses = new ArrayList<>();
        List<String> baselineMisses = new ArrayList<>();
        for (Map.Entry<String, Function<String, String>> type : queryTypes.entrySet()) {
            int typeBaseline = 0;
            int typeCurrent = 0;
            for (int i = 0; i < PLACES.length; i++) {
                long placeId = i + 1L;
                String query = type.getValue().apply(PLACES[i][1]);
                boolean baseline = baselineSearch(query).contains(placeId);
                boolean current = currentSearch(query).contains(placeId);
                typeBaseline += baseline ? 1 : 0;
                typeCurrent += current ? 1 : 0;
                if (!baseline) {
                    baselineMisses.add(query);
                }
                if (!current) {
                    currentMisses.add(query);
                }
            }
            total += PLACES.length;
            baselineHitsByType.put(type.getKey(), typeBaseline);
            currentHitsByType.put(type.getKey(), typeCurrent);
        }
        return new Measurement(total, baselineHitsByType, currentHitsByType,
            baselineMisses.stream().distinct().toList(), currentMisses.stream().distinct().toList());
    }

    private record Measurement(
        int total,
        Map<String, Integer> baselineHitsByType,
        Map<String, Integer> currentHitsByType,
        List<String> baselineMisses,
        List<String> currentMisses
    ) {

        int baselineHits() {
            return baselineHitsByType.values().stream().mapToInt(Integer::intValue).sum();
        }

        int currentHits() {
            return currentHitsByType.values().stream().mapToInt(Integer::intValue).sum();
        }
    }

    private static List<Long> currentSearch(String query) {
        return adapter.search(SEOUL_LAT, SEOUL_LNG, query, LockerSearchFilter.empty(), TOP_K)
            .candidates().stream().map(LockerSearchCandidate::placeId).toList();
    }

    /** 언어별 원본 매칭 필드를 추가하기 전처럼 자동완성 필드만으로 찾는다. */
    private static List<Long> baselineSearch(String query) {
        String keyword = SearchTextNormalizer.normalize(query);
        Query autocompleteOnly = Query.of(q -> q.bool(b -> b
            .should(s -> s.match(m -> m.field("placeSearchNames.autocomplete").query(keyword)))
            .should(s -> s.match(m -> m.field("lockerSearchNames.autocomplete").query(keyword)))
            .minimumShouldMatch("1")));
        NativeQuery nativeQuery = NativeQuery.builder()
            .withQuery(autocompleteOnly)
            .withPageable(PageRequest.of(0, TOP_K))
            .build();
        return template.search(nativeQuery, LockerSuggestDocument.class).getSearchHits().stream()
            .map(hit -> hit.getContent().getPlaceId()).toList();
    }

    private static LockerSuggestDocument document(long id, String koreanName, String englishName) {
        List<String> placeNames = List.of(
            SearchTextNormalizer.normalize(koreanName), SearchTextNormalizer.normalize(englishName));
        List<String> lockerNames = List.of(
            SearchTextNormalizer.normalize(koreanName + " 물품보관함"),
            SearchTextNormalizer.normalize(englishName + " Locker"));
        double lat = SEOUL_LAT + id * 0.001;
        double lng = SEOUL_LNG + id * 0.001;
        return LockerSuggestDocument.builder()
            .id(String.valueOf(id))
            .lockerId(id)
            .lockerName(koreanName + " 물품보관함")
            .lockerNameDecomposed(HangulUtils.decompose(koreanName + " 물품보관함"))
            .lockerSearchNames(lockerNames)
            .lockerSearchNamesDecomposed(lockerNames.stream().map(HangulUtils::decompose).toList())
            .roadAddress("서울특별시")
            .searchAddresses(List.of("서울특별시"))
            .searchAddressesDecomposed(List.of(HangulUtils.decompose("서울특별시")))
            .lockerType("SUBWAY_STATION")
            .lockerSize(List.of("SMALL"))
            .updatedAt(LocalDateTime.of(2026, 11, 27, 0, 0))
            .placeId(id)
            .lockerCount(1)
            .placeName(koreanName)
            .placeNameDecomposed(HangulUtils.decompose(koreanName))
            .placeSearchNames(placeNames)
            .placeSearchNamesDecomposed(placeNames.stream().map(HangulUtils::decompose).toList())
            .location(new GeoPoint(lat, lng))
            .placeLocation(new GeoPoint(lat, lng))
            .localizedPlaceNames(Map.of("en", englishName))
            .localizedLockerNames(Map.of("en", englishName + " Locker"))
            .build();
    }

    private static String pct(int hits, int total) {
        return String.format("%d/%d (%.1f%%)", hits, total, hits * 100.0 / total);
    }

    private static void write() throws IOException {
        Path out = Path.of("build/reports/search/locker-search-recall.md");
        Files.createDirectories(out.getParent());
        Files.write(out, REPORT);
    }
}
