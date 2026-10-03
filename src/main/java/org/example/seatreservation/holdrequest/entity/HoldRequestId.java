package org.example.seatreservation.holdrequest.entity;

import jakarta.persistence.*;
import java.io.Serializable;
import java.util.Objects;

/** 사용자별 멱등 요청 키를 값으로 식별한다. */
@Embeddable
public class HoldRequestId implements Serializable {
    @Column(name = "user_id", nullable = false, length = 128)
    private String userId;
    @Column(name = "idempotency_key", nullable = false, length = 128)
    private String idempotencyKey;

    /** JPA가 복합 키를 복원할 때 사용한다. */
    protected HoldRequestId() {}

    /** 키를 구성하는 두 값을 저장한다. */
    public HoldRequestId(String userId, String idempotencyKey) {
        this.userId = userId;
        this.idempotencyKey = idempotencyKey;
    }

    /** user_id을 반환한다. */
    public String getUserId() { return userId; }

    /** idempotency_key을 반환한다. */
    public String getIdempotencyKey() { return idempotencyKey; }

    /** 두 키 구성값이 모두 같은지 비교한다. */
    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof HoldRequestId that)) return false;
        return Objects.equals(userId, that.userId) && Objects.equals(idempotencyKey, that.idempotencyKey);
    }

    /** 동등한 복합 키에 같은 해시값을 제공한다. */
    @Override
    public int hashCode() { return Objects.hash(userId, idempotencyKey); }
}
