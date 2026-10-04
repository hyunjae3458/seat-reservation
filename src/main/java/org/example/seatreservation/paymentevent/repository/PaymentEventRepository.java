package org.example.seatreservation.paymentevent.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import java.time.Instant;
import org.example.seatreservation.paymentevent.entity.PaymentEvent;

/** 이벤트 조회와 덮어쓰기 없는 삽입을 제공한다. 중복 PK는 트랜잭션 전체를 롤백한다. */
public interface PaymentEventRepository extends JpaRepository<PaymentEvent, String> {
    /** 할당된 문자열 ID의 JPA merge가 기존 내용을 덮어쓰지 않도록 INSERT만 실행한다. */
    @Modifying
    @Query(value = """
            INSERT INTO payment_event(event_id,payment_id,hold_id,event_type,occurred_at,received_at,processed_at,processing_result,reason_code)
            VALUES (:eventId,:paymentId,:holdId,:eventType,:occurredAt,:receivedAt,:processedAt,:result,:reason)
            """, nativeQuery = true)
    void insert(@Param("eventId") String eventId, @Param("paymentId") long paymentId, @Param("holdId") long holdId,
                @Param("eventType") String eventType, @Param("occurredAt") Instant occurredAt,
                @Param("receivedAt") Instant receivedAt, @Param("processedAt") Instant processedAt,
                @Param("result") String result, @Param("reason") String reason);
}
