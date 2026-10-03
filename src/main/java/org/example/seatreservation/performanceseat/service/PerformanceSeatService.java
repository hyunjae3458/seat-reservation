package org.example.seatreservation.performanceseat.service;

import lombok.RequiredArgsConstructor;
import java.time.Instant;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.example.seatreservation.common.exception.ApiException;
import org.example.seatreservation.common.exception.ErrorCode;
import org.example.seatreservation.common.persistence.DatabaseOperations;
import org.example.seatreservation.performance.repository.PerformanceRepository;
import org.example.seatreservation.performanceseat.repository.PerformanceSeatRepository;
import org.example.seatreservation.performanceseat.entity.PerformanceSeat;
import org.example.seatreservation.performanceseat.enums.SeatStatus;
import org.example.seatreservation.performanceseat.dto.SeatResponse;
import org.example.seatreservation.performanceseat.dto.SeatsResponse;

/** 공연 좌석의 저장 상태와 만료 시각을 읽어 현재 판매 가능 상태를 제공한다. */
@Service
// final 필드의 필수 의존성을 주입하는 생성자를 Lombok이 생성한다.
@RequiredArgsConstructor
public class PerformanceSeatService {
    private final PerformanceRepository performanceRepository;
    private final PerformanceSeatRepository performanceSeatRepository;
    private final DatabaseOperations databaseOperations;

    /** 공연 존재를 확인하고 한 관측 시각으로 좌석별 유효 상태를 계산한다. */
    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    public SeatsResponse seats(long performanceId) {
        if (performanceId <= 0) throw new ApiException(ErrorCode.INVALID_REQUEST);
        if (!performanceRepository.existsById(performanceId)) throw new ApiException(ErrorCode.PERFORMANCE_NOT_FOUND);
        var found = performanceSeatRepository.findByPerformance(performanceId);
        Instant now = databaseOperations.now();
        return new SeatsResponse(performanceId, found.stream().map(seat -> response(seat, now)).toList());
    }

    /** 만료된 HELD만 가용으로 표시하며 저장 상태와 SOLD 좌석을 변경하지 않는다. */
    private SeatResponse response(PerformanceSeat seat, Instant now) {
        SeatStatus status = seat.getStatus();
        Instant expiry = seat.getCurrentHold() == null ? null : seat.getCurrentHold().getExpiresAt();
        if (status == SeatStatus.HELD && expiry == null) throw new ApiException(ErrorCode.INTERNAL_ERROR);
        if (status == SeatStatus.HELD && !now.isBefore(expiry)) status = SeatStatus.AVAILABLE;
        return new SeatResponse(seat.getId(), seat.getSeatNumber(), status, status == SeatStatus.HELD ? expiry : null);
    }
}
