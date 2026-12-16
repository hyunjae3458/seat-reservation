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
        // JDBC로 현재 트랜잭션의 잠금 대기 한도를 설정한다. 아래 JPA 작업도 같은 트랜잭션에 참여한다.
        databaseOperations.setLockWait(holdProperties.getLockWait().toMillis());
        // 이 메서드 초입의 DB 관측 시각이다. 제공자의 발생 시각(occurredAt)이나 승인 판단 시각과 구분한다.
        Instant receivedAt = databaseOperations.now();
        // 이미 커밋된 동일 이벤트라면 내용 일치 여부만 확인하고 당시 결과를 재사용한다.
        Optional<PaymentEvent> existing = paymentEventRepository.findById(paymentEventCommand.eventId());
        if (existing.isPresent()) return replay(existing.get(), paymentEventCommand);
        long holdId = paymentRepository.findHoldId(paymentEventCommand.paymentId())
                .orElseThrow(() -> new ApiException(ErrorCode.PAYMENT_NOT_FOUND));
        if (holdId != paymentEventCommand.holdId()) throw new ApiException(ErrorCode.PAYMENT_HOLD_MISMATCH);
        // 결제와 선점의 연결을 확인한 뒤 선점 → 결제 순으로 잠근다. 좌석 잠금은 아래에서 이어진다.
        SeatHold seatHold = holdRepository.lockById(holdId).orElseThrow(() -> new ApiException(ErrorCode.INTERNAL_ERROR));
        Payment payment = paymentRepository.lockById(paymentEventCommand.paymentId())
                .orElseThrow(() -> new ApiException(ErrorCode.PAYMENT_NOT_FOUND));
        if (payment.getHoldId() != holdId) throw new ApiException(ErrorCode.PAYMENT_HOLD_MISMATCH);
        // 같은 결제의 선행 트랜잭션을 기다렸다면 새로운 문장으로 커밋된 이벤트를 다시 확인한다.
        // 첫 조회에서는 없었어도 잠금 대기 중 다른 요청이 같은 이벤트를 커밋했을 수 있다.
        // 후속 요청 입장에서 잠금을 획득했을 당시에는 이미 선행 요청이 이벤트를 커밋했을 수도 있음.
        // READ COMMITTED의 새 조회로 확인하여 이미 처리된 이벤트를 다시 업무 처리하지 않는다.
        existing = paymentEventRepository.findById(paymentEventCommand.eventId());
        if (existing.isPresent()) return replay(existing.get(), paymentEventCommand);
        // 현재 엔티티 상태와 별개로 이번 이벤트의 처리 결과·사유를 정한다. 아래에서 이력을 저장하고 응답에 담는다.
        ProcessingResult processingResult;
        ReasonCode reasonCode = null;
        PaymentFollowUp paymentFollowUp = paymentFollowUpRepository.findByPaymentId(payment.getId()).orElse(null);
        // 후속 조치가 있다면 최초 원인 이벤트와의 연결이 올바른지 검증한다. 모순은 정상 중복으로 숨기지 않는다.
        if (paymentFollowUp != null) validateFollowUp(paymentFollowUp);
        /*
         * 현재 상황: 결제가 이미 취소된 상태이며 승인 또는 취소 이벤트가 들어왔다.
         * 처리 목적: 취소 후 늦은 승인으로 결제·좌석을 되살리지 않고 취소의 최종성을 유지한다.
         * 동일 eventId는 위에서 반환했으므로 여기서는 새로운 eventId의 무변경 결과를 남긴다.
         */
        if (payment.getStatus() == PaymentStatus.CANCELLED) {
            processingResult = ProcessingResult.NO_CHANGE;
            reasonCode = ReasonCode.ALREADY_CANCELLED;
        } else if (paymentEventCommand.status() == PaymentEventType.APPROVED && payment.getStatus() == PaymentStatus.APPROVED) {
            /*
             * 현재 상황: 결제가 이미 APPROVED인데 다른 ID의 승인 이벤트가 들어왔다.
             * 처리 목적: 기존 판매 확정 또는 후속 조치 필요 결론을 유지하며 승인 처리를 반복하지 않는다.
             * APPROVED는 결제 승인 사실이므로 좌석까지 확정됐다는 뜻은 아니다.
             */
            processingResult = ProcessingResult.NO_CHANGE;
            reasonCode = ReasonCode.ALREADY_APPROVED;
        } else {
            /*
             * 현재 상황: 위에서 CANCELLED 결제와 APPROVED 결제의 반복 승인을 제외했다.
             * 여기에는 PENDING + APPROVED, PENDING + CANCELLED, APPROVED + CANCELLED만 들어온다.
             * 처리 목적: 최초 승인 또는 제공자 취소를 선점·결제·전체 대상 좌석에 원자적으로 반영한다.
             */
            // hold_seat에 보존된 원래 대상 전체를 ID 오름차순으로 SELECT FOR UPDATE 한다.
            // 예: H1의 좌석을 H2가 재선점했다면 H1의 현재 소유 좌석만 조회할 경우 그 좌석이 빠진다.
            // 원래 대상을 모두 봐야 일부 좌석만 확정하는 일을 막고, 취소 시에도 현재 소유자를 확인할 수 있다.
            // 잠그는 것은 대상 좌석 행이며 H2 선점 행까지 추가로 잠그는 것은 아니다.
            // 지금 좌석 - 선점 관계 테이블에서 현재 확인하려는 선점에 관한 좌석을 확인해서 해당 좌석들의 행을 잠금
            List<PerformanceSeat> performanceSeats = performanceSeatRepository.lockByHoldId(holdId);
            // 정상 선점은 최소 한 좌석과 연결되어야 한다. 비어 있으면 매진이 아니라 관계 데이터의 모순이다.
            if (performanceSeats.isEmpty()) throw new ApiException(ErrorCode.INTERNAL_ERROR);
            // 잠금 대기 중 선점이 만료될 수 있으므로 필요한 잠금을 모두 확보한 뒤 DB 실제 시각을 읽는다.
            // 제공자의 발생 시각이나 트랜잭션 시작 시각이 아니라 이 처리 시각으로 만료·예외 상한을 판단한다.
            Instant instant = databaseOperations.now();
            if (paymentEventCommand.status() == PaymentEventType.CANCELLED) {
                /*
                 * 현재 상황: PENDING 또는 APPROVED 결제에 제공자의 취소 완료 이벤트가 도착했다.
                 * 처리 목적: 승인 전 취소와 판매 후 취소를 모두 반영하고 해당 선점의 남은 권리를 종료한다.
                 * 외부 취소를 새로 실행하는 코드가 아니라, 전달받은 취소 완료 사실을 기록하는 경로다.
                 */
                // 결제를 CANCELLED로 바꾸고 변경 시각을 기록한다.
                payment.cancel(instant);
                // HELD가 아직 유효하면 CANCELLED, 이미 만료됐으면 EXPIRED로 바꾼다.
                // CONFIRMED는 CANCELLED로 바꾸되 confirmedAt은 보존한다. 기존 EXPIRED/CANCELLED는 유지한다.
                // 사용자 취소와 구분하므로 userCancelledAt을 새로 기록하거나 덮어쓰지 않는다.
                seatHold.cancelByProvider(instant);
                // 현재 소유가 이 선점일 때만 AVAILABLE·소유자 없음으로 바꾼다. HELD 제한이 없어 SOLD도 해제한다.
                // H1 취소 시 현재 소유자가 H2인 좌석은 건드리지 않는다. 원래 대상이라는 사실만으로 해제하지 않는다.
                for (PerformanceSeat performanceSeat : performanceSeats) performanceSeat.releaseAfterPaymentCancellation(seatHold);
                // 환불 등 후속 조치 필요 기록이 있었다면 제공자 취소 완료를 근거로 COMPLETED 처리한다.
                // 최초 원인 이벤트·사유는 보존하고, 없던 후속 조치를 취소만으로 새로 만들지는 않는다.
                if (paymentFollowUp != null) paymentFollowUp.complete(instant);
                processingResult = ProcessingResult.PAYMENT_CANCELLED;
            } else {
                /*
                 * 현재 상황: 이벤트는 APPROVED이고 결제는 PENDING인 최초 승인 경로다.
                 * 처리 목적: 제공자 승인 사실과 우리 좌석 확정 가능 여부를 구분해서 기록한다.
                 * 기존 후속 조치는 이전 승인에서 확정 불가로 결정했을 때 생성되므로,
                 * 정상 데이터라면 결제도 이미 APPROVED(또는 이후 CANCELLED)여야 한다.
                 * PENDING인 이 경로에 후속 조치가 남아 있으면 업무 거절이 아니라 데이터 모순이다.
                 */
                if (paymentFollowUp != null) throw new ApiException(ErrorCode.INTERNAL_ERROR);
                // null: 전체 좌석 확정 가능. 사유 코드: 정상적인 정책상 확정 불가. 예외: 데이터 모순으로 전체 롤백.
                // 모든 좌석을 검증한 뒤 변경하므로 하나라도 불가하면 부분 판매 확정으로 진행하지 않는다.
                reasonCode = rejectionReason(seatHold, performanceSeats, instant);
                // 좌석 확정 불가여도 외부에서 결제가 승인됐다는 사실은 남겨야 환불 등의 후속 처리가 가능하다.
                // 이 호출은 결제 PENDING → APPROVED 변경이며, 좌석 판매 확정이나 실제 외부 결제 실행이 아니다.
                payment.approve(instant);
                if (reasonCode == null) {
                    /*
                     * 현재 상황: 정상 기간 또는 허용된 만료 후 기간에서 전체 좌석 검증을 통과했다.
                     * 처리 목적: 선점과 모든 대상 좌석을 함께 확정하고 예외 확정 여부도 이력에 남긴다.
                     */
                    // 승인 허용 여부는 이미 rejectionReason에서 판단했다. late는 결과에 예외 확정 표시를 남기는 용도다.
                    boolean late = !instant.isBefore(seatHold.getExpiresAt());
                    // 선점을 CONFIRMED로 바꾸고 판단 시각을 기록한다. 아직 DB 커밋 완료를 뜻하지 않는다.
                    seatHold.confirm(instant);
                    // 검증을 통과한 전체 좌석을 SOLD·현재 소유 H1로 변경한다. 만료된 다른 선점 소유도 인계할 수 있다.
                    for (PerformanceSeat performanceSeat : performanceSeats) performanceSeat.sellTo(seatHold);
                    processingResult = ProcessingResult.HOLD_CONFIRMED;
                    reasonCode = late ? ReasonCode.LATE_CONFIRMATION : null;
                } else {
                    /*
                     * 현재 상황: 사용자 취소·예외 기간 초과·좌석 불가 중 하나로 확정할 수 없다.
                     * 처리 목적: 결제 승인 사실은 보존하고 좌석 권리를 정리한 뒤 후속 조치 필요 결과를 커밋한다.
                     * 예외를 던져 승인 사실까지 롤백하는 기술적 실패와 구분한다.
                     */
                    // 저장 상태가 HELD이면 EXPIRED로 종료한다. 이미 CANCELLED/EXPIRED이면 그 이력을 유지한다.
                    seatHold.rejectApproval(instant);
                    // releaseFrom은 이 선점 소유이면서 HELD인 좌석만 해제한다. SOLD는 해제하지 않는다.
                    // 제공자 취소의 releaseAfterPaymentCancellation과 달리 판매 취소 권한을 의미하지 않는다.
                    // H1의 일부 좌석을 H2가 재선점했다면 H2 소유는 보존하고 H1에 남은 HELD 좌석만 해제한다.
                    for (PerformanceSeat performanceSeat : performanceSeats) performanceSeat.releaseFrom(seatHold);
                    processingResult = ProcessingResult.FOLLOW_UP_REQUIRED;
                }
            }
        }
        // 위 분기가 정한 processingResult와 reasonCode는 현재 상태 조회용이 아니라 이번 이벤트의 당시 결론이다.
        // processedAt은 분기 처리 후 기록 시각이며 잠금 후 정책 판단에 사용한 instant와 구분한다.
        Instant processedAt = databaseOperations.now();
        // INSERT만 허용한다. 다른 선점에서 같은 eventId를 먼저 커밋했으면 이 트랜잭션 전체를 롤백한다.
        paymentEventRepository.insert(paymentEventCommand.eventId(), payment.getId(), holdId,
                paymentEventCommand.status().name(), paymentEventCommand.occurredAt(), receivedAt, processedAt,
                processingResult.name(), reasonCode == null ? null : reasonCode.name());
        // 업무상 확정 불가인 최초 승인에만 REQUIRED 기록을 만든다. 실제 환불 호출이나 작업자 실행은 하지 않는다.
        // 원인 eventId와 reasonCode를 남겨 이후 제공자 취소 시 완료 처리할 수 있게 한다.
        if (processingResult == ProcessingResult.FOLLOW_UP_REQUIRED) {
            paymentFollowUpRepository.save(new PaymentFollowUp(payment.getId(), paymentEventCommand.eventId(), reasonCode, processedAt));
        }
        // 응답 객체를 구성해 반환한 뒤 Spring 트랜잭션 프록시가 커밋을 완료해야 호출자에게 정상 반환된다.
        // 엔티티 변경·이벤트 INSERT·후속 조치 저장은 한 트랜잭션이다. 도중 오류나 커밋 실패 시 전체 롤백된다.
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
        /*
         * 최초 승인에서 좌석 확정 가능성을 읽기·검증만 한다. 이 메서드 자체는 엔티티 상태를 변경하지 않는다.
         * null은 확정 가능, ReasonCode는 기록하고 커밋할 업무상 확정 불가, INTERNAL_ERROR는 롤백할 데이터 모순이다.
         * 사용자 취소 → 시간 상한 → 좌석 순으로 대표 사유를 선택하므로 앞에서 거절되면 뒤 검사는 수행하지 않는다.
         */
        // 사용자가 취소한 선점은 좌석이 비어 있어도 복구하지 않는다. 외부 승인 발생 시각이 앞서도 마찬가지다.
        if (seatHold.getUserCancelledAt() != null) return ReasonCode.USER_CANCELLED;
        // 사용자 취소가 아닌 최초 승인 대상은 HELD 또는 EXPIRED여야 한다. 그 외 상태는 정상 경로와 모순된다.
        if (seatHold.getStatus() != HoldStatus.HELD && seatHold.getStatus() != HoldStatus.EXPIRED) {
            throw new ApiException(ErrorCode.INTERNAL_ERROR);
        }
        // 만료 + 예외 허용 기간에 정확히 도달한 때부터는 확정 불가다. 좌석이 비었어도 상한을 넘길 수 없다.
        if (!instant.isBefore(seatHold.getExpiresAt().plus(paymentProperties.getLateApprovalWindow()))) {
            return ReasonCode.LATE_APPROVAL_WINDOW_EXCEEDED;
        }
        // 만료 시각과 같으면 만료 후 경로다. 저장 상태가 HELD로 남아 있어도 실제 기한으로 구분한다.
        boolean late = !instant.isBefore(seatHold.getExpiresAt());
        boolean available = true;
        for (PerformanceSeat performanceSeat : performanceSeats) {
            SeatHold ownerSeatHold = performanceSeat.getCurrentHold();
            /*
             * 현재 상황: 독점 선점 기간 안이다. 모든 대상 좌석이 이 선점의 HELD여야 정상이다.
             * 이때 소유자가 없거나 바뀌거나 SOLD라면 단순 매진이 아니라 독점 보장의 모순이므로 롤백한다.
             */
            if (!late) {
                if (performanceSeat.getStatus() != SeatStatus.HELD || ownerSeatHold == null
                        || !ownerSeatHold.getId().equals(seatHold.getId())) throw new ApiException(ErrorCode.INTERNAL_ERROR);
                continue;
            }
            /*
             * 현재 상황: 만료 시각 이상이면서 예외 확정 상한 미만이다. 독점권은 끝났지만 전체 좌석이 가용하면 확정 가능하다.
             * 다른 유효 선점이나 판매 완료는 정상적인 경합 결과이므로 SEAT_UNAVAILABLE로 처리한다.
             * 좌석 상태·소유자·원래 관계가 모순된 경우는 정상 거절로 덮지 않고 INTERNAL_ERROR로 처리한다.
             */
            if (performanceSeat.getStatus() == SeatStatus.AVAILABLE) {
                // AVAILABLE이면 현재 소유자가 없어야 한다. 소유자가 없는 정상 가용 좌석은 확정 후보로 둔다.
                if (ownerSeatHold != null) throw new ApiException(ErrorCode.INTERNAL_ERROR);
            } else {
                // HELD/SOLD는 소유 선점이 있어야 하며 그 선점의 원래 대상에도 해당 좌석이 포함되어야 한다.
                if (ownerSeatHold == null || !holdSeatRepository.existsById(new HoldSeatId(ownerSeatHold.getId(), performanceSeat.getId()))) {
                    throw new ApiException(ErrorCode.INTERNAL_ERROR);
                }
                if (performanceSeat.getStatus() == SeatStatus.SOLD) {
                    // SOLD와 CONFIRMED의 짝이 맞으면 정상적인 판매 완료로서 가용하지 않다. 짝이 틀리면 데이터 모순이다.
                    if (ownerSeatHold.getStatus() != HoldStatus.CONFIRMED) throw new ApiException(ErrorCode.INTERNAL_ERROR);
                    available = false;
                } else {
                    // HELD 좌석의 소유 선점은 HELD/EXPIRED여야 한다. 종료·확정 상태와 HELD 좌석의 조합은 모순이다.
                    if (ownerSeatHold.getStatus() != HoldStatus.HELD && ownerSeatHold.getStatus() != HoldStatus.EXPIRED) {
                        throw new ApiException(ErrorCode.INTERNAL_ERROR);
                    }
                    // H1의 원래 좌석을 H2가 소유하고 H2 기한이 남았다면 H1의 예외 확정을 거절한다.
                    // H1 자신이 계속 소유하거나 H2도 이미 만료됐다면 이 좌석은 재사용 가능하다.
                    // 여기서는 가용성만 판단하며, H2 선점 자체의 상태를 변경하지 않는다.
                    if (!ownerSeatHold.getId().equals(seatHold.getId()) && instant.isBefore(ownerSeatHold.getExpiresAt())) available = false;
                }
            }
        }
        // 한 좌석이 불가해도 나머지를 계속 검사해 뒤쪽 데이터 모순을 놓치지 않는다. 전체 가용일 때만 null이다.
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
