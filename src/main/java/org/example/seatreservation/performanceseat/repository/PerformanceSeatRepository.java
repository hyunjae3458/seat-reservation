package org.example.seatreservation.performanceseat.repository;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.example.seatreservation.performanceseat.entity.PerformanceSeat;

/** 좌석의 기본 CRUD와 조회·잠금 쿼리를 선언한다. 트랜잭션 범위는 서비스에서 관리한다. */
public interface PerformanceSeatRepository extends JpaRepository<PerformanceSeat, Long> {
    /** 대상 좌석만 ID 오름차순으로 잠그며 좌석을 이전에 소유했던 선점 행은 잠그지 않는다. */
    @Query(value = "SELECT * FROM performance_seat WHERE id IN (:ids) ORDER BY id FOR UPDATE", nativeQuery = true)
    List<PerformanceSeat> lockSeats(@Param("ids") List<Long> ids);

    /** 원래 선점 대상 좌석을 오름차순으로 잠그되 다른 선점 행에는 잠금을 전파하지 않는다. */
    @Query(value = """
            SELECT * FROM performance_seat WHERE id IN
            (SELECT performance_seat_id FROM hold_seat WHERE hold_id = :holdId)
            ORDER BY id FOR UPDATE
            """, nativeQuery = true)
    List<PerformanceSeat> lockByHoldId(@Param("holdId") long holdId);

    /** 공연 좌석과 현재 소유 선점을 함께 조회하여 좌석 ID 순서대로 반환한다. */
    @Query("""
            select s from PerformanceSeat s left join fetch s.currentHold
            where s.performance.id = :performanceId order by s.id
            """)
    List<PerformanceSeat> findByPerformance(@Param("performanceId") long performanceId);
}
