package org.example.seatreservation.payment.entity;

import jakarta.persistence.*;
import java.time.Instant;
import org.example.seatreservation.payment.enums.PaymentStatus;

/** 선점당 하나의 결제 준비 기록과 현재 결제 상태를 매핑한다. */
@Entity
@Table(name = "payment")
public class Payment {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(name = "hold_id", nullable = false, unique = true)
    private Long holdId;
    @Enumerated(EnumType.STRING) @Column(nullable = false)
    private PaymentStatus status;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /** JPA가 저장된 결제를 복원한다. */
    protected Payment() {}

    /** 외부 호출 없이 유효 선점의 대기 결제를 만든다. */
    public Payment(long holdId, Instant instant) {
        this.holdId = holdId;
        status = PaymentStatus.PENDING;
        createdAt = updatedAt = instant;
    }

    /** 대기 상태의 최초 승인만 반영하며 이미 끝난 결과는 유지한다. */
    public void approve(Instant instant) {
        if (status == PaymentStatus.PENDING) {
            status = PaymentStatus.APPROVED;
            updatedAt = instant;
        }
    }

    /** 제공자 취소 완료를 반영하고 반복 통지로 시각을 덮어쓰지 않는다. */
    public void cancel(Instant instant) {
        if (status != PaymentStatus.CANCELLED) {
            status = PaymentStatus.CANCELLED;
            updatedAt = instant;
        }
    }
    /** 결제 ID를 반환한다. */
    public Long getId() { return id; }
    /** 연결된 선점 ID를 반환한다. */
    public Long getHoldId() { return holdId; }
    /** 현재 결제 상태를 반환한다. */
    public PaymentStatus getStatus() { return status; }
    /** 최초 준비 시각을 반환한다. */
    public Instant getCreatedAt() { return createdAt; }
    /** 마지막 상태 변경 시각을 반환한다. */
    public Instant getUpdatedAt() { return updatedAt; }
}
