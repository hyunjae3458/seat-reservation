package org.example.seatreservation.paymentevent.entity;

import jakarta.persistence.*;
import java.time.Instant;
import org.example.seatreservation.paymentevent.dto.PaymentEventCommand;
import org.example.seatreservation.paymentevent.dto.PaymentEventResponse;
import org.example.seatreservation.paymentevent.enums.*;

/** 이벤트의 정규화된 입력과 처리 당시 결과를 저장하며 연결은 명시적 ID로 검증한다. */
@Entity
@Table(name = "payment_event")
public class PaymentEvent {
    @Id @Column(name = "event_id")
    private String eventId;
    @Column(name = "payment_id", nullable = false)
    private Long paymentId;
    @Column(name = "hold_id", nullable = false)
    private Long holdId;
    @Enumerated(EnumType.STRING) @Column(name = "event_type", nullable = false)
    private PaymentEventType eventType;
    @Column(name = "occurred_at", nullable = false)
    private Instant occurredAt;
    @Column(name = "received_at", nullable = false)
    private Instant receivedAt;
    @Column(name = "processed_at", nullable = false)
    private Instant processedAt;
    @Enumerated(EnumType.STRING) @Column(name = "processing_result", nullable = false)
    private ProcessingResult processingResult;
    @Enumerated(EnumType.STRING) @Column(name = "reason_code")
    private ReasonCode reasonCode;

    /** JPA가 불변 이벤트 기록을 복원한다. */
    protected PaymentEvent() {}

    /** 신규 이벤트의 입력·서버 시각·업무 결과를 함께 만든다. */
    public PaymentEvent(PaymentEventCommand paymentEventCommand, Instant receivedAt, Instant processedAt,
                        ProcessingResult processingResult, ReasonCode reasonCode) {
        eventId = paymentEventCommand.eventId();
        paymentId = paymentEventCommand.paymentId();
        holdId = paymentEventCommand.holdId();
        eventType = paymentEventCommand.status();
        occurredAt = paymentEventCommand.occurredAt();
        this.receivedAt = receivedAt;
        this.processedAt = processedAt;
        this.processingResult = processingResult;
        this.reasonCode = reasonCode;
    }

    /** 시각 표기 대신 실제 시각을 포함한 모든 업무 입력을 비교한다. */
    public boolean matches(PaymentEventCommand paymentEventCommand) {
        return paymentId == paymentEventCommand.paymentId() && holdId == paymentEventCommand.holdId()
                && eventType == paymentEventCommand.status() && occurredAt.equals(paymentEventCommand.occurredAt());
    }

    /** 후속 상태가 달라져도 해당 이벤트의 당시 결과를 반환한다. */
    public PaymentEventResponse response() { return new PaymentEventResponse(eventId, processingResult, reasonCode); }
    /** 이벤트 ID를 반환한다. */
    public String getEventId() { return eventId; }
    /** 연결 결제 ID를 반환한다. */
    public Long getPaymentId() { return paymentId; }
    /** 이벤트 종류를 반환한다. */
    public PaymentEventType getEventType() { return eventType; }
    /** 처리 당시 결과를 반환한다. */
    public ProcessingResult getProcessingResult() { return processingResult; }
    /** 처리 당시 사유를 반환한다. */
    public ReasonCode getReasonCode() { return reasonCode; }
}
