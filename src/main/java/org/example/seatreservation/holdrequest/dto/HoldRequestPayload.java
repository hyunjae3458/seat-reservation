package org.example.seatreservation.holdrequest.dto;

import java.util.List;

/** 검증과 좌석 정렬을 마친 뒤 JSON으로 저장하고 의미 비교할 요청 내용이다. */
public record HoldRequestPayload(long performanceId, List<Long> seatIds) {}
