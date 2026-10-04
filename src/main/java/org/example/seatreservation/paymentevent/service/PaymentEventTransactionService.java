package org.example.seatreservation.paymentevent.service;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.example.seatreservation.common.exception.*;
import org.example.seatreservation.common.persistence.DatabaseOperations;
import org.example.seatreservation.hold.config.HoldProperties;
import org.example.seatreservation.hold.entity.SeatHold;
import org.example.seatreservation.hold.enums.HoldStatus;
import org.example.seatreservation.hold.repository.HoldRepository;
import org.example.seatreservation.holdseat.entity.HoldSeatId;
import org.example.seatreservation.holdseat.repository.HoldSeatRepository;
import org.example.seatreservation.payment.config.PaymentProperties;
import org.example.seatreservation.payment.entity.Payment;
import org.example.seatreservation.payment.enums.PaymentStatus;
import org.example.seatreservation.payment.repository.PaymentRepository;
import org.example.seatreservation.paymentevent.dto.*;
import org.example.seatreservation.paymentevent.entity.PaymentEvent;
import org.example.seatreservation.paymentevent.enums.*;
import org.example.seatreservation.paymentevent.repository.PaymentEventRepository;
import org.example.seatreservation.paymentfollowup.entity.PaymentFollowUp;
import org.example.seatreservation.paymentfollowup.repository.PaymentFollowUpRepository;
import org.example.seatreservation.performanceseat.entity.PerformanceSeat;
import org.example.seatreservation.performanceseat.enums.SeatStatus;
import org.example.seatreservation.performanceseat.repository.PerformanceSeatRepository;

/** 선점·결제·좌석과 이벤트·후속 조치 변경을 하나의 트랜잭션으로 커밋한다. */
@Service
// final 의존성 주입 생성자를 Lombok으로 생성한다.
@RequiredArgsConstructor
public class PaymentEventTransactionService {
    private final HoldRepository holdRepository;
    private final PaymentRepository paymentRepository;
    private final PerformanceSeatRepository performanceSeatRepository;
    private final HoldSeatRepository holdSeatRepository;
    private final PaymentEventRepository paymentEventRepository;
    private final PaymentFollowUpRepository paymentFollowUpRepository;
    private final DatabaseOperations databaseOperations;
    private final HoldProperties holdProperties;
    private final PaymentProperties paymentProperties;

    /** 연결을 확인한 뒤 선점→결제→좌석 순서로 잠그고 최초 또는 중복 결과를 저장한다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PaymentEventResponse process(PaymentEventCommand paymentEventCommand) {
        databaseOperations.setLockWait(holdProperties.getLockWait().toMillis());
        Instant receivedAt = databaseOperations.now();
        Optional<PaymentEvent> existing = paymentEventRepository.findById(paymentEventCommand.eventId());
        if (existing.isPresent()) return replay(existing.get(), paymentEventCommand);
        long holdId = paymentRepository.findHoldId(paymentEventCommand.paymentId())
                .orElseThrow(() -> new ApiException(ErrorCode.PAYMENT_NOT_FOUND));
        if (holdId != paymentEventCommand.holdId()) throw new ApiException(ErrorCode.PAYMENT_HOLD_MISMATCH);
        SeatHold seatHold = holdRepository.lockById(holdId).orElseThrow(() -> new ApiException(ErrorCode.INTERNAL_ERROR));
        Payment payment = paymentRepository.lockById(paymentEventCommand.paymentId())
                .orElseThrow(() -> new ApiException(ErrorCode.PAYMENT_NOT_FOUND));
        if (payment.getHoldId() != holdId) throw new ApiException(ErrorCode.PAYMENT_HOLD_MISMATCH);
        // 같은 결제의 선행 트랜잭션을 기다렸다면 새로운 문장으로 커밋된 이벤트를 다시 확인한다.
        existing = paymentEventRepository.findById(paymentEventCommand.eventId());
        if (existing.isPresent()) return replay(existing.get(), paymentEventCommand);
        ProcessingResult processingResult;
        ReasonCode reasonCode = null;
        PaymentFollowUp paymentFollowUp = paymentFollowUpRepository.findByPaymentId(payment.getId()).orElse(null);
        if (paymentFollowUp != null) validateFollowUp(paymentFollowUp);
        if (payment.getStatus() == PaymentStatus.CANCELLED) {
            processingResult = ProcessingResult.NO_CHANGE;
            reasonCode = ReasonCode.ALREADY_CANCELLED;
        } else if (paymentEventCommand.status() == PaymentEventType.APPROVED && payment.getStatus() == PaymentStatus.APPROVED) {
            processingResult = ProcessingResult.NO_CHANGE;
            reasonCode = ReasonCode.ALREADY_APPROVED;
        } else {
            List<PerformanceSeat> performanceSeats = performanceSeatRepository.lockByHoldId(holdId);
            if (performanceSeats.isEmpty()) throw new ApiException(ErrorCode.INTERNAL_ERROR);
            Instant instant = databaseOperations.now();
            if (paymentEventCommand.status() == PaymentEventType.CANCELLED) {
                payment.cancel(instant);
                seatHold.cancelByProvider(instant);
                for (PerformanceSeat performanceSeat : performanceSeats) performanceSeat.releaseAfterPaymentCancellation(seatHold);
                if (paymentFollowUp != null) paymentFollowUp.complete(instant);
                processingResult = ProcessingResult.PAYMENT_CANCELLED;
            } else {
                if (paymentFollowUp != null) throw new ApiException(ErrorCode.INTERNAL_ERROR);
                reasonCode = rejectionReason(seatHold, performanceSeats, instant);
                payment.approve(instant);
                if (reasonCode == null) {
                    boolean late = !instant.isBefore(seatHold.getExpiresAt());
                    seatHold.confirm(instant);
                    for (PerformanceSeat performanceSeat : performanceSeats) performanceSeat.sellTo(seatHold);
                    processingResult = ProcessingResult.HOLD_CONFIRMED;
                    reasonCode = late ? ReasonCode.LATE_CONFIRMATION : null;
                } else {
                    seatHold.rejectApproval(instant);
                    for (PerformanceSeat performanceSeat : performanceSeats) performanceSeat.releaseFrom(seatHold);
                    processingResult = ProcessingResult.FOLLOW_UP_REQUIRED;
                }
            }
        }
        Instant processedAt = databaseOperations.now();
        // INSERT만 허용한다. 다른 선점에서 같은 eventId를 먼저 커밋했으면 이 트랜잭션 전체를 롤백한다.
        paymentEventRepository.insert(paymentEventCommand.eventId(), payment.getId(), holdId,
                paymentEventCommand.status().name(), paymentEventCommand.occurredAt(), receivedAt, processedAt,
                processingResult.name(), reasonCode == null ? null : reasonCode.name());
        if (processingResult == ProcessingResult.FOLLOW_UP_REQUIRED) {
            paymentFollowUpRepository.save(new PaymentFollowUp(payment.getId(), paymentEventCommand.eventId(), reasonCode, processedAt));
        }
        return new PaymentEventResponse(paymentEventCommand.eventId(), processingResult, reasonCode);
    }

    /** 유일성 충돌의 롤백이 끝난 뒤 별도 트랜잭션에서 승자가 커밋한 내용을 확인한다. */
    @Transactional(readOnly = true, isolation = Isolation.READ_COMMITTED)
    public Optional<PaymentEventResponse> replayCommitted(PaymentEventCommand paymentEventCommand) {
        return paymentEventRepository.findById(paymentEventCommand.eventId()).map(paymentEvent -> replay(paymentEvent, paymentEventCommand));
    }

    /** 같은 ID의 의미상 동일 요청에만 과거 결과를 반환한다. */
    private PaymentEventResponse replay(PaymentEvent paymentEvent, PaymentEventCommand paymentEventCommand) {
        if (!paymentEvent.matches(paymentEventCommand)) throw new ApiException(ErrorCode.EVENT_ID_CONFLICT);
        return paymentEvent.response();
    }

    /** 취소 의도→시간 상한→전체 좌석 가용성 순서로 대표 실패 사유를 선택한다. */
    private ReasonCode rejectionReason(SeatHold seatHold, List<PerformanceSeat> performanceSeats, Instant instant) {
        if (seatHold.getUserCancelledAt() != null) return ReasonCode.USER_CANCELLED;
        if (seatHold.getStatus() != HoldStatus.HELD && seatHold.getStatus() != HoldStatus.EXPIRED) {
            throw new ApiException(ErrorCode.INTERNAL_ERROR);
        }
        if (!instant.isBefore(seatHold.getExpiresAt().plus(paymentProperties.getLateApprovalWindow()))) {
            return ReasonCode.LATE_APPROVAL_WINDOW_EXCEEDED;
        }
        boolean late = !instant.isBefore(seatHold.getExpiresAt());
        boolean available = true;
        for (PerformanceSeat performanceSeat : performanceSeats) {
            SeatHold ownerSeatHold = performanceSeat.getCurrentHold();
            if (!late) {
                if (performanceSeat.getStatus() != SeatStatus.HELD || ownerSeatHold == null
                        || !ownerSeatHold.getId().equals(seatHold.getId())) throw new ApiException(ErrorCode.INTERNAL_ERROR);
                continue;
            }
            if (performanceSeat.getStatus() == SeatStatus.AVAILABLE) {
                if (ownerSeatHold != null) throw new ApiException(ErrorCode.INTERNAL_ERROR);
            } else {
                if (ownerSeatHold == null || !holdSeatRepository.existsById(new HoldSeatId(ownerSeatHold.getId(), performanceSeat.getId()))) {
                    throw new ApiException(ErrorCode.INTERNAL_ERROR);
                }
                if (performanceSeat.getStatus() == SeatStatus.SOLD) {
                    if (ownerSeatHold.getStatus() != HoldStatus.CONFIRMED) throw new ApiException(ErrorCode.INTERNAL_ERROR);
                    available = false;
                } else {
                    if (ownerSeatHold.getStatus() != HoldStatus.HELD && ownerSeatHold.getStatus() != HoldStatus.EXPIRED) {
                        throw new ApiException(ErrorCode.INTERNAL_ERROR);
                    }
                    if (!ownerSeatHold.getId().equals(seatHold.getId()) && instant.isBefore(ownerSeatHold.getExpiresAt())) available = false;
                }
            }
        }
        return available ? null : ReasonCode.SEAT_UNAVAILABLE;
    }

    /** 외래 키만으로 보장되지 않는 최초 원인 이벤트의 결제·종류·결과·사유 일치를 검증한다. */
    private void validateFollowUp(PaymentFollowUp paymentFollowUp) {
        PaymentEvent paymentEvent = paymentEventRepository.findById(paymentFollowUp.getSourceEventId())
                .orElseThrow(() -> new ApiException(ErrorCode.INTERNAL_ERROR));
        if (!paymentEvent.getPaymentId().equals(paymentFollowUp.getPaymentId())
                || paymentEvent.getEventType() != PaymentEventType.APPROVED
                || paymentEvent.getProcessingResult() != ProcessingResult.FOLLOW_UP_REQUIRED
                || paymentEvent.getReasonCode() != paymentFollowUp.getReasonCode()) throw new ApiException(ErrorCode.INTERNAL_ERROR);
    }
}
