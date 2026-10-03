package org.example.seatreservation.performanceseat.service;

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
public class PerformanceSeatService {
    private final PerformanceRepository performanceRepository;
    private final PerformanceSeatRepository performanceSeatRepository;
    private final DatabaseOperations databaseOperations;

    /** 공연·좌석 저장소와 읽기 전용 READ COMMITTED 트랜잭션을 준비한다. */
    public PerformanceSeatService(PerformanceRepository performanceRepository, PerformanceSeatRepository performanceSeatRepository,
                                  DatabaseOperations databaseOperations) {
        this.performanceRepository = performanceRepository;
        this.performanceSeatRepository = performanceSeatRepository;
        this.databaseOperations = databaseOperations;
    }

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
