package org.example.seatreservation.holdseat.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.example.seatreservation.holdseat.entity.HoldSeat;
import org.example.seatreservation.holdseat.entity.HoldSeatId;

/** HoldSeat 엔티티의 기본 저장·조회 기능을 Spring Data JPA에 위임한다. */
public interface HoldSeatRepository extends JpaRepository<HoldSeat, HoldSeatId> {}
