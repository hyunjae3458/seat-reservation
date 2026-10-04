package org.example.seatreservation.payment.repository;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.example.seatreservation.payment.entity.Payment;

/** 결제 기본 저장과 선점 연결 조회·결제 행 잠금을 제공한다. */
public interface PaymentRepository extends JpaRepository<Payment, Long> {
    /** 선점 잠금 아래 기존 결제를 확인해 준비 요청을 재사용한다. */
    Optional<Payment> findByHoldId(Long holdId);

    /** 엔티티를 미리 로딩하지 않고 연결 ID만 읽어 선점 우선 잠금 순서를 정한다. */
    @Query("select p.holdId from Payment p where p.id = :id")
    Optional<Long> findHoldId(@Param("id") long id);

    /** 선점 잠금 다음에 결제 행의 최신 상태를 잠가 읽는다. */
    @Query(value = "SELECT * FROM payment WHERE id = :id FOR UPDATE", nativeQuery = true)
    Optional<Payment> lockById(@Param("id") long id);
}
