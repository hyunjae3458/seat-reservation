package org.example.seatreservation.payment.service;

import java.time.Instant;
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
import org.example.seatreservation.payment.dto.PaymentResponse;
import org.example.seatreservation.payment.entity.Payment;
import org.example.seatreservation.payment.repository.PaymentRepository;

/** 선점 잠금과 유일성 제약 아래 외부 호출 없이 대기 결제를 하나만 준비한다. */
@Service
// final 의존성 주입 생성자를 Lombok으로 생성한다.
@RequiredArgsConstructor
public class PaymentPreparationService {
    private final HoldRepository holdRepository;
    private final PaymentRepository paymentRepository;
    private final DatabaseOperations databaseOperations;
    private final HoldProperties holdProperties;

    /** 소유자를 검증하고 기존 결제를 우선 반환하며 만료 전 유효 선점에만 새 결제를 만든다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PaymentResponse prepare(String userId, long holdId) {
        // 유저 식별id, 선점 식별id 검증
        if (holdId <= 0 || userId == null || userId.isBlank() || userId.length() > 128 || !userId.equals(userId.strip())) {
            throw new ApiException(ErrorCode.INVALID_REQUEST);
        }
        // 잠금 획득 대기 3초
        databaseOperations.setLockWait(holdProperties.getLockWait().toMillis());
        // 선점에 대한 잠금 획득
        SeatHold seatHold = holdRepository.lockById(holdId).orElseThrow(() -> new ApiException(ErrorCode.HOLD_NOT_FOUND));
        if (!seatHold.getUserId().equals(userId)) throw new ApiException(ErrorCode.HOLD_FORBIDDEN);
        // 선점에 대한 결제 정보 조회
        Payment payment = paymentRepository.findByHoldId(holdId).orElse(null);
        // 기존 결제 정보가 없다면 데이터베이스 현재 시점으로 새로 만듬
        if (payment == null) {
            Instant instant = databaseOperations.now();
            if (seatHold.effectiveStatus(instant) != HoldStatus.HELD || seatHold.getUserCancelledAt() != null) {
                throw new ApiException(ErrorCode.HOLD_NOT_PAYABLE);
            }
            payment = paymentRepository.save(new Payment(holdId, instant));
        }
        // 이미 있다면 기존 결제 정보 반환(멱등성)
        return new PaymentResponse(payment.getId(), payment.getHoldId(), payment.getStatus());
    }
}
