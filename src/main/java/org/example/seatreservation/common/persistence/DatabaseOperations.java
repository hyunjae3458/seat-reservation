package org.example.seatreservation.common.persistence;

import lombok.RequiredArgsConstructor;
import java.time.Instant;
import java.time.OffsetDateTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** PostgreSQL의 트랜잭션별 잠금 대기 설정과 실제 DB 시각 조회를 담당한다. */
@Repository
// final 필드의 필수 의존성을 주입하는 생성자를 Lombok이 생성한다.
@RequiredArgsConstructor
public class DatabaseOperations {
    private final JdbcTemplate jdbcTemplate;

    /** 현재 트랜잭션의 개별 잠금 획득 대기 한도를 지정한다. */
    public void setLockWait(long milliseconds) {
        jdbcTemplate.queryForObject("SELECT set_config('lock_timeout', ?, true)", String.class, milliseconds + "ms");
    }

    /** 트랜잭션 시작 시각이 아닌 호출 시점의 DB 시각을 반환한다. */
    public Instant now() {
        return jdbcTemplate.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
    }
}
