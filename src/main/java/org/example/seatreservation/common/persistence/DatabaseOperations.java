package org.example.seatreservation.common.persistence;

import java.time.Instant;
import java.time.OffsetDateTime;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** PostgreSQL의 트랜잭션별 잠금 대기 설정과 실제 DB 시각 조회를 담당한다. */
@Repository
public class DatabaseOperations {
    private final JdbcTemplate jdbcTemplate;

    /** JPA 트랜잭션에 참여하는 JDBC 도구를 주입받는다. */
    public DatabaseOperations(JdbcTemplate jdbcTemplate) { this.jdbcTemplate = jdbcTemplate; }

    /** 현재 트랜잭션의 개별 잠금 획득 대기 한도를 지정한다. */
    public void setLockWait(long milliseconds) {
        jdbcTemplate.queryForObject("SELECT set_config('lock_timeout', ?, true)", String.class, milliseconds + "ms");
    }

    /** 트랜잭션 시작 시각이 아닌 호출 시점의 DB 시각을 반환한다. */
    public Instant now() {
        return jdbcTemplate.queryForObject("SELECT clock_timestamp()", OffsetDateTime.class).toInstant();
    }
}
