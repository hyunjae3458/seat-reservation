package org.example.seatreservation.hold.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.example.seatreservation.hold.entity.SeatHold;

/** SeatHold 엔티티의 기본 저장·조회 기능을 Spring Data JPA에 위임한다. */
public interface HoldRepository extends JpaRepository<SeatHold, Long> {}
