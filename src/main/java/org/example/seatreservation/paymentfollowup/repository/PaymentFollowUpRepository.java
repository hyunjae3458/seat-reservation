package org.example.seatreservation.paymentfollowup.repository;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.example.seatreservation.paymentfollowup.entity.PaymentFollowUp;

/** 선점·결제 잠금으로 직렬화된 후속 조치의 저장과 결제별 조회를 제공한다. */
public interface PaymentFollowUpRepository extends JpaRepository<PaymentFollowUp, Long> {
    /** 결제당 최대 하나인 기존 필요·완료 기록을 조회한다. */
    Optional<PaymentFollowUp> findByPaymentId(Long paymentId);
}
