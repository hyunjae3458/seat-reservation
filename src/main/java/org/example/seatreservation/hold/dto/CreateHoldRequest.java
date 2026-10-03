package org.example.seatreservation.hold.dto;

import java.util.List;

/** 검증 전 HTTP 요청의 공연 ID와 좌석 목록을 받는다. */
public record CreateHoldRequest(Long performanceId, List<Long> seatIds) {}
