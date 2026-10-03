package org.example.seatreservation.holdseat.entity;

import jakarta.persistence.*;
import java.io.Serializable;
import java.util.Objects;

/** 선점과 원래 좌석 관계의 복합 키를 값으로 식별한다. */
@Embeddable
public class HoldSeatId implements Serializable {
    @Column(name = "hold_id", nullable = false)
    private Long holdId;
    @Column(name = "performance_seat_id", nullable = false)
    private Long performanceSeatId;

    /** JPA가 복합 키를 복원할 때 사용한다. */
    protected HoldSeatId() {}

    /** 키를 구성하는 두 값을 저장한다. */
    public HoldSeatId(Long holdId, Long performanceSeatId) {
        this.holdId = holdId;
        this.performanceSeatId = performanceSeatId;
    }

    /** hold_id을 반환한다. */
    public Long getHoldId() { return holdId; }

    /** performance_seat_id을 반환한다. */
    public Long getPerformanceSeatId() { return performanceSeatId; }

    /** 두 키 구성값이 모두 같은지 비교한다. */
    @Override
    public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof HoldSeatId that)) return false;
        return Objects.equals(holdId, that.holdId) && Objects.equals(performanceSeatId, that.performanceSeatId);
    }

    /** 동등한 복합 키에 같은 해시값을 제공한다. */
    @Override
    public int hashCode() { return Objects.hash(holdId, performanceSeatId); }
}
