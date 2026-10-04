package org.example.seatreservation.paymentfollowup.entity;

import jakarta.persistence.*;
import java.time.Instant;
import org.example.seatreservation.paymentfollowup.enums.FollowUpStatus;
import org.example.seatreservation.paymentevent.enums.ReasonCode;

/** 결제당 하나의 환불 필요 기록과 최초 원인 및 제공자 취소 완료를 보존한다. */
@Entity
@Table(name = "payment_follow_up")
public class PaymentFollowUp {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(name = "payment_id", nullable = false, unique = true)
    private Long paymentId;
    @Column(name = "source_event_id", nullable = false)
    private String sourceEventId;
    @Enumerated(EnumType.STRING) @Column(name = "reason_code", nullable = false)
    private ReasonCode reasonCode;
    @Enumerated(EnumType.STRING) @Column(nullable = false)
    private FollowUpStatus status;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
    @Column(name = "requested_at")
    private Instant requestedAt;
    @Column(name = "completed_at")
    private Instant completedAt;

    /** JPA가 저장된 후속 조치를 복원한다. */
    protected PaymentFollowUp() {}

    /** 확정 불가 승인과 동일 트랜잭션에서 최초 필요 사실을 기록한다. */
    public PaymentFollowUp(long paymentId, String sourceEventId, ReasonCode reasonCode, Instant instant) {
        this.paymentId = paymentId;
        this.sourceEventId = sourceEventId;
        this.reasonCode = reasonCode;
        status = FollowUpStatus.REQUIRED;
        createdAt = updatedAt = instant;
    }
    /** 제공자 취소 완료가 확인됐을 때만 완료로 바꾸며 최초 원인은 보존한다. */
    public void complete(Instant instant) {
        if (status != FollowUpStatus.COMPLETED) {
            status = FollowUpStatus.COMPLETED;
            completedAt = updatedAt = instant;
        }
    }
    /** 최초 원인 이벤트 ID를 반환한다. */
    public String getSourceEventId() { return sourceEventId; }
    /** 후속 조치 대상 결제를 반환한다. */
    public Long getPaymentId() { return paymentId; }
    /** 최초 확정 불가 사유를 반환한다. */
    public ReasonCode getReasonCode() { return reasonCode; }
}
