package org.example.seatreservation.paymentevent.service;

import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.example.seatreservation.common.exception.*;
import org.example.seatreservation.paymentevent.dto.*;

/** 입력 검증과 진단 로그, 롤백 뒤 이벤트 중복 확인을 업무 트랜잭션 밖에서 조정한다. */
@Service
// final 의존성 주입 생성자를 Lombok으로 생성한다.
@RequiredArgsConstructor
public class PaymentEventService {
    private static final Logger log = LoggerFactory.getLogger(PaymentEventService.class);
    private final PaymentEventTransactionService paymentEventTransactionService;

    /** 최초 처리를 요청하고 유일성 충돌일 때만 롤백 후 기존 커밋 결과를 확인한다. */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public PaymentEventResponse receive(PaymentEventRequest paymentEventRequest) {
        PaymentEventCommand paymentEventCommand = normalize(paymentEventRequest);
        try {
            try {
                return paymentEventTransactionService.process(paymentEventCommand);
            } catch (RuntimeException runtimeException) {
                if (!isUniqueViolation(runtimeException)) throw runtimeException;
                return paymentEventTransactionService.replayCommitted(paymentEventCommand).orElseThrow(() -> runtimeException);
            }
        } catch (ApiException apiException) {
            if (apiException.code() == ErrorCode.PAYMENT_NOT_FOUND || apiException.code() == ErrorCode.PAYMENT_HOLD_MISMATCH
                    || apiException.code() == ErrorCode.EVENT_ID_CONFLICT) {
                log.warn("Payment event rejected: eventId={} paymentId={} holdId={} code={}",
                        paymentEventCommand.eventId(), paymentEventCommand.paymentId(), paymentEventCommand.holdId(), apiException.code());
            }
            throw apiException;
        }
    }

    /** 오프셋 필수·소수 최대 6자리 형식과 ID를 검증하고 같은 실제 시각으로 정규화한다. */
    private PaymentEventCommand normalize(PaymentEventRequest paymentEventRequest) {
        if (paymentEventRequest == null || paymentEventRequest.eventId() == null || paymentEventRequest.eventId().isBlank()
                || paymentEventRequest.eventId().length() > 128 || !paymentEventRequest.eventId().equals(paymentEventRequest.eventId().strip())
                || paymentEventRequest.eventId().chars().anyMatch(Character::isISOControl)
                || paymentEventRequest.paymentId() == null || paymentEventRequest.paymentId() <= 0
                || paymentEventRequest.holdId() == null || paymentEventRequest.holdId() <= 0 || paymentEventRequest.status() == null
                || paymentEventRequest.occurredAt() == null
                || !paymentEventRequest.occurredAt().matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,6})?(Z|[+-]\\d{2}:\\d{2})")) {
            throw new ApiException(ErrorCode.INVALID_REQUEST);
        }
        try {
            return new PaymentEventCommand(paymentEventRequest.eventId(), paymentEventRequest.paymentId(), paymentEventRequest.holdId(),
                    paymentEventRequest.status(), OffsetDateTime.parse(paymentEventRequest.occurredAt()).toInstant());
        } catch (DateTimeParseException dateTimeParseException) {
            throw new ApiException(ErrorCode.INVALID_REQUEST);
        }
    }

    /** 실제 DB 유일성 위반만 식별하며 잠금 초과·연결 실패에는 업무 자동 재시도를 하지 않는다. */
    private boolean isUniqueViolation(RuntimeException runtimeException) {
        for (Throwable throwable = runtimeException; throwable != null; throwable = throwable.getCause()) {
            if (throwable instanceof SQLException sqlException && "23505".equals(sqlException.getSQLState())) return true;
        }
        return false;
    }
}
