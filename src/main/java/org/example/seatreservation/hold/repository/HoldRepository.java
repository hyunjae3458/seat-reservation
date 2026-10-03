package org.example.seatreservation.hold.repository;

import java.util.Optional;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.jpa.repository.JpaRepository;
import org.example.seatreservation.hold.entity.SeatHold;

/** SeatHold 엔티티의 기본 저장·조회 기능을 Spring Data JPA에 위임한다. */
public interface HoldRepository extends JpaRepository<SeatHold, Long> {
    /** 기존 선점의 상태 전이를 직렬화하며 연결된 좌석은 별도로 잠근다. */
    @Query(value = "SELECT * FROM seat_hold WHERE id = :id FOR UPDATE", nativeQuery = true)
    Optional<SeatHold> lockById(@Param("id") long id);
}
