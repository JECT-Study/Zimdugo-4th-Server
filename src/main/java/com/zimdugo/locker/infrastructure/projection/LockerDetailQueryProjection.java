package com.zimdugo.locker.infrastructure.projection;

import java.time.LocalDateTime;
import java.time.LocalTime;

public interface LockerDetailQueryProjection {
    Long getLockerId();
    String getLockerName();
    String getRoadAddress();
    double getLatitude();
    double getLongitude();
    double getDistanceMeters();
    Long getPlaceId();
    String getPlaceName();
    String getLockerType();
    String getIndoorOutdoorType();
    String getGroundLevelType();
    Integer getFloor();
    Integer getMinPrice();
    Integer getMaxPrice();
    String getDetailInfo();
    LocalTime getStartTime();
    LocalTime getEndTime();
    int getAccurateVoteCount();
    int getInaccurateVoteCount();
    LocalDateTime getCreatedAt();
    LocalDateTime getUpdatedAt();
    Boolean getIsFavorite();
    Boolean getIsAccurateVoted();
    Boolean getIsInaccurateVoted();
    Integer getSmallAvailableCount();
    Integer getMediumAvailableCount();
    Integer getLargeAvailableCount();
    LocalDateTime getRealtimeFetchedAt();
    LocalDateTime getRealtimeOldestFetchedAt();
}
