package com.zimdugo.admin.i18n;

import com.zimdugo.locker.infrastructure.persistence.PlaceEntity;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** 검색 문서를 다시 만들어야 하는 장소. 삭제된 보관함은 커밋 뒤에 장소를 알 수 없어 변경 시점에 담아 둔다. */
public record LockerContentI18nChangedEvent(Set<Long> placeIds) {

    public static LockerContentI18nChangedEvent of(PlaceEntity... places) {
        return new LockerContentI18nChangedEvent(Stream.of(places)
            .filter(Objects::nonNull)
            .map(PlaceEntity::getId)
            .collect(Collectors.toSet()));
    }
}
