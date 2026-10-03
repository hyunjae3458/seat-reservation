package org.example.seatreservation;

import java.sql.Connection;
import javax.sql.DataSource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@DisplayName("PostgreSQL 연결 검증")
class SeatReservationApplicationTests {

    private static final Logger log = LoggerFactory.getLogger(SeatReservationApplicationTests.class);

    @Autowired
    private DataSource dataSource;

    @Autowired
    private Environment environment;

    @Test
    @DisplayName("PostgreSQL 연결과 READ COMMITTED 적용을 검증하고 세션 시간대를 기록한다")
    void connectsToPostgresWithReadCommitted() throws Exception {
        // given: PostgreSQL 연결을 얻고 읽기 전용 트랜잭션을 준비한다.
        try (var connection = dataSource.getConnection()) {
            assertEquals("PostgreSQL", connection.getMetaData().getDatabaseProductName());
            connection.setReadOnly(true);
            connection.setAutoCommit(false);
            try {

                // when: 읽기 전용 트랜잭션에서 연결 정보와 세션 설정을 조회한다.
                try (var statement = connection.createStatement();
                     var result = statement.executeQuery("""
                             SELECT 1 AS probe, current_database() AS database_name,
                                    current_user AS database_user,
                                    current_setting('transaction_isolation') AS isolation_level,
                                    current_setting('TimeZone') AS session_timezone
                             """)) {

                    // then: 결과와 DB 상태를 검증한다.
                    assertTrue(result.next());
                    assertEquals(1, result.getInt("probe"));
                    assertEquals(connection.getCatalog(), result.getString("database_name"));
                    assertEquals(environment.getRequiredProperty("spring.datasource.username"),
                            result.getString("database_user"));
                    assertEquals("read committed", result.getString("isolation_level"));
                    assertEquals(Connection.TRANSACTION_READ_COMMITTED, connection.getTransactionIsolation());
                    assertFalse(result.getString("session_timezone").isBlank());
                    log.info("DB connection verified: database={}, user={}, isolation={}, timezone={}",
                            result.getString("database_name"), result.getString("database_user"),
                            result.getString("isolation_level"), result.getString("session_timezone"));
                    assertFalse(result.next());
                }
            } finally {
                connection.rollback();
            }
        }
    }
}
