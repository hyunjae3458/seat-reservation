package org.example.seatreservation.hold.service;

import java.time.Instant;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.example.seatreservation.common.exception.ApiException;
import org.example.seatreservation.common.exception.ErrorCode;
import org.example.seatreservation.common.persistence.DatabaseOperations;
import org.example.seatreservation.hold.config.HoldProperties;
import org.example.seatreservation.hold.entity.SeatHold;
import org.example.seatreservation.hold.enums.HoldStatus;
import org.example.seatreservation.hold.repository.HoldRepository;
import org.example.seatreservation.performanceseat.entity.PerformanceSeat;
import org.example.seatreservation.performanceseat.enums.SeatStatus;
import org.example.seatreservation.performanceseat.repository.PerformanceSeatRepository;

/** 기존 선점의 사용자 취소와 아직 소유한 좌석의 해제를 원자적으로 처리한다. */
@Service
// final 필드의 필수 의존성을 주입하는 생성자를 Lombok이 생성한다.
@RequiredArgsConstructor
public class HoldCancellationService {
    private final HoldRepository holdRepository;
    private final PerformanceSeatRepository performanceSeatRepository;
    private final DatabaseOperations databaseOperations;
    private final HoldProperties holdProperties;

    /** 소유자를 검증하고 선점·좌석 잠금 후 최초 사용자 취소와 전체 좌석 해제를 커밋한다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void cancel(String userId, long holdId) {
        if (userId == null || userId.isBlank() || userId.length() > 128 || !userId.equals(userId.strip())) {
            throw new ApiException(ErrorCode.INVALID_REQUEST);
        }
        SeatHold seatHold = lockHold(holdId);
        if (!seatHold.getUserId().equals(userId)) throw new ApiException(ErrorCode.HOLD_FORBIDDEN);
        if (seatHold.getStatus() == HoldStatus.CONFIRMED) throw new ApiException(ErrorCode.HOLD_ALREADY_CONFIRMED);
        if (seatHold.getUserCancelledAt() != null || seatHold.getStatus() == HoldStatus.CANCELLED) return;
        List<PerformanceSeat> performanceSeats = performanceSeatRepository.lockByHoldId(holdId);
        Instant instant = databaseOperations.now();
        releaseOwnedSeats(seatHold, performanceSeats);
        seatHold.cancelByUser(instant);
    }

    /** 공통 대기 제한을 적용하고 기존 선점 행을 가장 먼저 잠근다. */
    private SeatHold lockHold(long holdId) {
        if (holdId <= 0) throw new ApiException(ErrorCode.INVALID_REQUEST);
        databaseOperations.setLockWait(holdProperties.getLockWait().toMillis());
        return holdRepository.lockById(holdId).orElseThrow(() -> new ApiException(ErrorCode.HOLD_NOT_FOUND));
    }

    /** 판매 좌석의 모순된 소유 상태는 롤백하고 다른 선점의 소유는 건드리지 않는다. */
    private void releaseOwnedSeats(SeatHold seatHold, List<PerformanceSeat> performanceSeats) {
        if (performanceSeats.isEmpty()) throw new ApiException(ErrorCode.INTERNAL_ERROR);
        for (PerformanceSeat performanceSeat : performanceSeats) {
            if (performanceSeat.getCurrentHold() != null
                    && performanceSeat.getCurrentHold().getId().equals(seatHold.getId())
                    && performanceSeat.getStatus() == SeatStatus.SOLD) {
                throw new ApiException(ErrorCode.INTERNAL_ERROR);
            }
            performanceSeat.releaseFrom(seatHold);
        }
    }
}
