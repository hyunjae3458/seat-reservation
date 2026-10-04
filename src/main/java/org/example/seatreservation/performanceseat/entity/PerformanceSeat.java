package org.example.seatreservation.performanceseat.entity;

import jakarta.persistence.*;
import org.example.seatreservation.performance.entity.Performance;
import org.example.seatreservation.hold.entity.SeatHold;
import org.example.seatreservation.performanceseat.enums.SeatStatus;

/** performance_seat 테이블의 공연별 좌석과 현재 판매 상태·소유 선점을 저장한다. */
@Entity
@Table(name = "performance_seat")
public class PerformanceSeat {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "performance_id", nullable = false)
    private Performance performance;
    @Column(name = "seat_number", nullable = false, length = 50)
    private String seatNumber;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20)
    private SeatStatus status;
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "current_hold_id")
    private SeatHold currentHold;

    /** JPA가 현재 좌석 상태를 복원할 때 사용한다. */
    protected PerformanceSeat() {}

    /** 잠금과 가용성 검증을 마친 좌석의 현재 소유를 새 선점으로 바꾼다. */
    public void assignTo(SeatHold hold) {
        this.status = SeatStatus.HELD;
        this.currentHold = hold;
    }

    /** 종료할 선점이 현재 소유한 HELD 좌석만 해제하고 재선점된 좌석은 보존한다. */
    public void releaseFrom(SeatHold seatHold) {
        if (status == SeatStatus.HELD && currentHold != null && currentHold.getId().equals(seatHold.getId())) {
            status = SeatStatus.AVAILABLE;
            currentHold = null;
        }
    }

    /** 전체 좌석의 확정 조건 검증 후 해당 선점의 판매 좌석으로 전환한다. */
    public void sellTo(SeatHold seatHold) {
        status = SeatStatus.SOLD;
        currentHold = seatHold;
    }

    /** 제공자 취소 완료에 한해 해당 선점 소유의 판매 또는 선점 좌석을 해제한다. */
    public void releaseAfterPaymentCancellation(SeatHold seatHold) {
        if (currentHold != null && currentHold.getId().equals(seatHold.getId())) {
            status = SeatStatus.AVAILABLE;
            currentHold = null;
        }
    }

    /** 공연 좌석 ID을 반환한다. */
    public Long getId() { return id; }

    /** 좌석이 속한 공연을 반환한다. */
    public Performance getPerformance() { return performance; }

    /** 표시용 좌석 번호을 반환한다. */
    public String getSeatNumber() { return seatNumber; }

    /** 저장된 좌석 상태을 반환한다. */
    public SeatStatus getStatus() { return status; }

    /** 현재 소유 선점을 반환한다. */
    public SeatHold getCurrentHold() { return currentHold; }

}
