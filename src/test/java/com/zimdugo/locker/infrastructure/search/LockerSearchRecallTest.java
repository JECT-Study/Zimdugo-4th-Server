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
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 영문 보관함 이름 검색 재현율 측정.
 * 자동완성 필드만 쓰던 검색과 현재 검색(자동완성 + 언어별 원본 매칭 필드)을 같은 질의 세트로 비교한다.
 * 결과는 build/reports/search/locker-search-recall.md 에 기록된다.
 */
@Testcontainers(disabledWithoutDocker = true)
class LockerSearchRecallTest {

    private static final int TOP_K = 10;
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
        IndexOperations indexOps = template.indexOps(LockerSuggestDocument.class);
        if (indexOps.exists()) {
            indexOps.delete();
        }
        indexOps.createWithMapping();

        List<LockerSuggestDocument> documents = new ArrayList<>();
        for (int i = 0; i < PLACES.length; i++) {
            documents.add(document(i + 1L, PLACES[i][0], PLACES[i][1]));
        }
        template.save(documents);
        indexOps.refresh();

        CurrentRequestLanguage language = mock(CurrentRequestLanguage.class);
        given(language.resolve()).willReturn(SupportedLanguage.ENGLISH);
        adapter = new LockerSearchCandidateReaderAdapter(template, language);
    }

    @Test
    void 영문_이름_검색_재현율() {
        new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(
                ElasticsearchRestClientAutoConfiguration.class,
                ElasticsearchClientAutoConfiguration.class,
                DataElasticsearchAutoConfiguration.class))
            .withPropertyValues("spring.elasticsearch.uris=http://"
                + ELASTICSEARCH.getHost() + ":" + ELASTICSEARCH.getMappedPort(9200))
            .run(context -> {
                setUp(context.getBean(ElasticsearchOperations.class));
                measureRecall();
            });
    }

    private void measureRecall() throws IOException {
        Map<String, Function<String, String>> queryTypes = new LinkedHashMap<>();
        queryTypes.put("전체 이름", name -> name);
        queryTypes.put("전체 이름 소문자", name -> name.toLowerCase());
        queryTypes.put("첫 단어", name -> name.split(" ")[0]);
        queryTypes.put("앞 두 단어", name -> {
            String[] words = name.split(" ");
            return String.join(" ", Arrays.copyOf(words, Math.min(2, words.length)));
        });
        queryTypes.put("Station 제외", name -> name.replace(" Station", ""));

        REPORT.add("# 영문 보관함 이름 검색 재현율 (Recall@" + TOP_K + ")");
        REPORT.add("");
        REPORT.add("- 장소 " + PLACES.length + "곳 (한글 이름 + 영문 번역), 질의 유형별로 정답 장소가 상위 " + TOP_K + "건에 포함되는 비율");
        REPORT.add("");
        REPORT.add("| 질의 유형 | 질의 수 | 자동완성 필드만 | 현재 검색 |");
        REPORT.add("| --- | ---: | ---: | ---: |");

        int total = 0;
        int baselineHits = 0;
        int currentHits = 0;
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
            baselineHits += typeBaseline;
            currentHits += typeCurrent;
            REPORT.add(String.format("| %s | %d | %s | %s |", type.getKey(), PLACES.length,
                pct(typeBaseline, PLACES.length), pct(typeCurrent, PLACES.length)));
        }
        REPORT.add(String.format("| 합계 | %d | %s | %s |", total, pct(baselineHits, total), pct(currentHits, total)));
        REPORT.add("");
        REPORT.add("자동완성 필드만 쓸 때 놓친 질의: " + baselineMisses.stream().distinct().toList());
        REPORT.add("");
        REPORT.add("현재 검색에서 놓친 질의: " + currentMisses.stream().distinct().toList());
        write();

        assertThat(currentHits).isGreaterThanOrEqualTo(baselineHits);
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
