package org.example.seatreservation.hold.entity;

import jakarta.persistence.*;
import java.time.Instant;
import org.example.seatreservation.hold.enums.HoldStatus;

/** seat_hold 테이블의 선점 소유자, 상태와 전체 생명주기 시각을 저장한다. */
@Entity
@Table(name = "seat_hold")
public class SeatHold {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(name = "user_id", nullable = false, length = 128)
    private String userId;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20)
    private HoldStatus status;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;
    @Column(name = "confirmed_at")
    private Instant confirmedAt;
    @Column(name = "user_cancelled_at")
    private Instant userCancelledAt;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /** JPA가 저장된 선점을 복원할 때 사용한다. */
    protected SeatHold() {}

    /** 최초 생성 시각과 만료 시각이 고정된 새 선점을 만든다. */
    public SeatHold(String userId, Instant createdAt, Instant expiresAt) {
        this.userId = userId;
        this.status = HoldStatus.HELD;
        this.createdAt = createdAt;
        this.expiresAt = expiresAt;
        this.updatedAt = createdAt;
    }

    /** 저장 상태를 변경하지 않고 관측 시각에 유효한 선점 상태를 계산한다. */
    public HoldStatus effectiveStatus(Instant observedAt) {
        return status == HoldStatus.HELD && !observedAt.isBefore(expiresAt) ? HoldStatus.EXPIRED : status;
    }

    /** 최초 사용자 취소 의도를 남기고 이미 만료된 권리의 상태는 EXPIRED로 보존한다. */
    public void cancelByUser(Instant instant) {
        if (userCancelledAt != null || status == HoldStatus.CANCELLED) return;
        status = effectiveStatus(instant) == HoldStatus.EXPIRED ? HoldStatus.EXPIRED : HoldStatus.CANCELLED;
        userCancelledAt = instant;
        updatedAt = instant;
    }

    /** 승인 판단을 통과한 선점을 확정하고 최초 확정 시각을 저장한다. */
    public void confirm(Instant instant) {
        status = HoldStatus.CONFIRMED;
        confirmedAt = instant;
        updatedAt = instant;
    }

    /** 최초 승인에서 확정 불가한 만료 선점의 권리를 종료한다. */
    public void rejectApproval(Instant instant) {
        if (status == HoldStatus.HELD) {
            status = HoldStatus.EXPIRED;
            updatedAt = instant;
        }
    }

    /** 제공자 취소는 사용자 취소 시각·기존 종료 이력·과거 확정 시각을 보존한다. */
    public void cancelByProvider(Instant instant) {
        if (status == HoldStatus.HELD || status == HoldStatus.CONFIRMED) {
            status = effectiveStatus(instant) == HoldStatus.EXPIRED ? HoldStatus.EXPIRED : HoldStatus.CANCELLED;
            updatedAt = instant;
        }
    }

    /** 선점 ID을 반환한다. */
    public Long getId() { return id; }

    /** 선점한 사용자 ID을 반환한다. */
    public String getUserId() { return userId; }

    /** 저장된 선점 상태을 반환한다. */
    public HoldStatus getStatus() { return status; }

    /** 최초 생성 시각을 반환한다. */
    public Instant getCreatedAt() { return createdAt; }

    /** 최초 만료 시각을 반환한다. */
    public Instant getExpiresAt() { return expiresAt; }

    /** 확정 시각을 반환한다. */
    public Instant getConfirmedAt() { return confirmedAt; }

    /** 사용자 취소 시각을 반환한다. */
    public Instant getUserCancelledAt() { return userCancelledAt; }

    /** 마지막 변경 시각을 반환한다. */
    public Instant getUpdatedAt() { return updatedAt; }

}
