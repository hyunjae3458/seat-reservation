package org.example.seatreservation.hold.dto;

import java.time.Instant;
import java.util.List;
import org.example.seatreservation.hold.enums.HoldStatus;

/** 선점 ID·대상 좌석·현재 상태와 최초 만료 시각을 반환하는 응답이다. */
public record HoldResponse(long holdId, long performanceId, List<Long> seatIds,
                       HoldStatus status, Instant expiresAt) {}
