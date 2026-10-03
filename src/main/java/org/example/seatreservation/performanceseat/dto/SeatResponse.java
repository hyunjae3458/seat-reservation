package org.example.seatreservation.performanceseat.dto;

import java.time.Instant;
import org.example.seatreservation.performanceseat.enums.SeatStatus;

/** 좌석 한 개의 표시 정보와 현재 가용 상태를 반환하는 응답이다. */
public record SeatResponse(long seatId, String seatNumber, SeatStatus status, Instant holdExpiresAt) {}
