package org.example.seatreservation.performance.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.example.seatreservation.performance.entity.Performance;

/** Performance 엔티티의 기본 저장·조회 기능을 Spring Data JPA에 위임한다. */
public interface PerformanceRepository extends JpaRepository<Performance, Long> {}
