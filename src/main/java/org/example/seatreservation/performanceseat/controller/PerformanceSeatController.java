package org.example.seatreservation.performanceseat.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;
import org.example.seatreservation.performanceseat.service.PerformanceSeatService;
import org.example.seatreservation.performanceseat.dto.SeatsResponse;

/** 공연별 좌석 조회 HTTP 요청을 공연 좌석 서비스로 전달한다. */
@RestController
public class PerformanceSeatController {
    private final PerformanceSeatService performanceSeatService;

    /** 좌석 조회 서비스를 주입받는다. */
    public PerformanceSeatController(PerformanceSeatService performanceSeatService) { this.performanceSeatService = performanceSeatService; }

    /** 공연의 좌석 번호와 현재 판매 가능 상태를 반환한다. */
    @GetMapping("/performances/{performanceId}/seats")
    public SeatsResponse seats(@PathVariable long performanceId) { return performanceSeatService.seats(performanceId); }
}
