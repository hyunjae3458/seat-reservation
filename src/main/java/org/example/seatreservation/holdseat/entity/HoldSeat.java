package org.example.seatreservation.holdseat.entity;

import jakarta.persistence.*;
import org.example.seatreservation.hold.entity.SeatHold;
import org.example.seatreservation.performanceseat.entity.PerformanceSeat;

/** hold_seat 테이블에 선점이 처음 요청한 좌석 관계를 보관한다. 현재 소유와 별개인 이력이다. */
@Entity
@Table(name = "hold_seat")
public class HoldSeat {
    @EmbeddedId
    private HoldSeatId id;
    @MapsId("holdId") @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "hold_id", nullable = false)
    private SeatHold hold;
    @MapsId("performanceSeatId") @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "performance_seat_id", nullable = false)
    private PerformanceSeat performanceSeat;

    /** JPA가 원래 좌석 관계를 복원할 때 사용한다. */
    protected HoldSeat() {}

    /** 선점과 좌석의 식별자로 변경하지 않을 원래 대상 관계를 만든다. */
    public HoldSeat(SeatHold hold, PerformanceSeat performanceSeat) {
        this.id = new HoldSeatId(hold.getId(), performanceSeat.getId());
        this.hold = hold;
        this.performanceSeat = performanceSeat;
    }

    /** 관계의 복합 키을 반환한다. */
    public HoldSeatId getId() { return id; }

    /** 원래 선점을 반환한다. */
    public SeatHold getHold() { return hold; }

    /** 원래 대상 좌석을 반환한다. */
    public PerformanceSeat getPerformanceSeat() { return performanceSeat; }

}
