package org.example.seatreservation.performanceseat.dto;

import java.util.List;

/** 공연과 해당 좌석 목록을 반환하는 응답이다. */
public record SeatsResponse(long performanceId, List<SeatResponse> seats) {}
