package org.example.seatreservation.holdrequest.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.example.seatreservation.holdrequest.entity.HoldRequest;
import org.example.seatreservation.holdrequest.entity.HoldRequestId;

/** 요청 기록의 기본 저장·조회와 PostgreSQL의 동일 키 충돌 조정을 담당한다. */
public interface HoldRequestRepository extends JpaRepository<HoldRequest, HoldRequestId> {
    /** 같은 키의 진행 중 트랜잭션을 기다리며 신규 키만 삽입하고 반영 행 수를 반환한다. */
    /** 삽인한 행의 수를 반환해서 멱등성으로 결과를 반환했는지 아니면 새로운 요청을 삽입했는지 판단한다 **/
    @Modifying
    @Query(value = """
            INSERT INTO hold_request(user_id, idempotency_key, request_payload, status, created_at)
            VALUES (:userId, :key, CAST(:payload AS json), 'PROCESSING', clock_timestamp())
            ON CONFLICT (user_id, idempotency_key) DO NOTHING
            """, nativeQuery = true)
    int claim(@Param("userId") String userId, @Param("key") String key, @Param("payload") String payload);
}
