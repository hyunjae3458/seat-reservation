package org.example.seatreservation;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@DisplayName("기본 스키마와 데이터 제약조건 검증")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatabaseSchemaTests {

    private static final String INSERT_EVENT = """
            INSERT INTO payment_event(event_id, payment_id, hold_id, event_type,
                                      occurred_at, received_at, processed_at, processing_result, reason_code)
            VALUES (?, ?, ?, ?, now(), now(), now(), ?, ?)
            """;
    private static final String INSERT_FOLLOW_UP = """
            INSERT INTO payment_follow_up(payment_id, source_event_id, reason_code, status,
                                          created_at, updated_at, requested_at, completed_at)
            VALUES (?, ?, ?, ?, now(), now(), ?, ?)
            """;

    @Autowired
    private DataSource dataSource;

    private final String schema = "db01_test_" + UUID.randomUUID().toString().replace("-", "");
    private Connection connection;
    private long performanceId;
    private long holdId;
    private long seatId;

    @BeforeAll
    void initializeIsolatedSchema() throws Exception {
        // Use only this test run's schema; never clean the application's schema.
        try (var setup = dataSource.getConnection(); var statement = setup.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
            try {
                setup.setSchema(schema);
                new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).populate(setup);
            } finally {
                setup.setSchema("public");
            }
        }
    }

    @AfterAll
    void removeOnlyOwnedSchema() throws Exception {
        try (var cleanup = dataSource.getConnection(); var statement = cleanup.createStatement()) {
            statement.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    @BeforeEach
    void createFixture() throws Exception {
        connection = dataSource.getConnection();
        connection.setSchema(schema);
        connection.setAutoCommit(false);
        performanceId = id("INSERT INTO performance(name) VALUES ('schema test') RETURNING id");
        holdId = newHold("user-a");
        seatId = id("INSERT INTO performance_seat(performance_id, seat_number, status) "
                + "VALUES (?, 'A1', 'AVAILABLE') RETURNING id", performanceId);
    }

    @AfterEach
    void rollbackFixture() throws Exception {
        if (connection != null) {
            try {
                connection.rollback();
                connection.setAutoCommit(true);
                connection.setSchema("public");
            } finally {
                connection.close();
            }
        }
    }

    @Test
    @DisplayName("schema.sql로 결제 이벤트와 후속 조치를 포함한 업무 테이블 8개를 생성한다")
    void schemaScriptCreatesEightBusinessTables() throws Exception {
        // given: @BeforeEach의 공연·선점·좌석을 사용하고 필요한 데이터를 준비한다.

        // when & then: 생성된 업무 테이블 수를 조회하고 검증한다.
        assertEquals(8, id("SELECT count(*) FROM information_schema.tables "
                + "WHERE table_schema = ? AND table_type = 'BASE TABLE'", schema));

        // then: 결과와 DB 상태를 검증한다.
        assertEquals(1, id("SELECT count(*) FROM performance WHERE id = ?", performanceId));
    }

    @Test
    @DisplayName("좌석은 존재하는 공연에 속하며 같은 공연 안에서 좌석 번호가 중복될 수 없다")
    void seatNumberIsUniqueWithinEachPerformance() throws Exception {
        // given: @BeforeEach의 공연·선점·좌석을 사용하고 필요한 데이터를 준비한다.

        // when & then: SQL을 실행해 허용 여부와 제약 위반을 검증한다.
        fails("23505", "INSERT INTO performance_seat(performance_id, seat_number, status) "
                + "VALUES (?, 'A1', 'AVAILABLE')", performanceId);
        long otherPerformance = id("INSERT INTO performance(name) VALUES ('other') RETURNING id");
        execute("INSERT INTO performance_seat(performance_id, seat_number, status) "
                + "VALUES (?, 'A1', 'AVAILABLE')", otherPerformance);
        fails("23503", "INSERT INTO performance_seat(performance_id, seat_number, status) "
                + "VALUES (-1, 'A1', 'AVAILABLE')");
    }

    @Test
    @DisplayName("AVAILABLE 좌석은 소유 선점이 없고 HELD와 SOLD 좌석은 유효한 소유 선점이 있어야 한다")
    void seatStateAndOwnerMustAgree() throws Exception {
        // given: @BeforeEach의 공연·선점·좌석을 사용하고 필요한 데이터를 준비한다.

        // when & then: SQL을 실행해 허용 여부와 제약 위반을 검증한다.
        fails("23514", "UPDATE performance_seat SET current_hold_id = ? WHERE id = ?", holdId, seatId);
        fails("23514", "UPDATE performance_seat SET status = 'HELD' WHERE id = ?", seatId);
        fails("23514", "UPDATE performance_seat SET status = 'SOLD' WHERE id = ?", seatId);
        fails("23514", "UPDATE performance_seat SET status = 'UNKNOWN' WHERE id = ?", seatId);
        fails("23502", "UPDATE performance_seat SET status = NULL WHERE id = ?", seatId);
        fails("23503", "UPDATE performance_seat SET status = 'HELD', current_hold_id = -1 WHERE id = ?", seatId);
        execute("UPDATE performance_seat SET status = 'HELD', current_hold_id = ? WHERE id = ?", holdId, seatId);
        execute("UPDATE performance_seat SET status = 'SOLD' WHERE id = ?", seatId);
        // A multi-seat hold must be able to own more than one row.
        execute("INSERT INTO performance_seat(performance_id, seat_number, status, current_hold_id) "
                + "VALUES (?, 'A2', 'HELD', ?)", performanceId, holdId);
    }

    @Test
    @DisplayName("선점과 좌석의 동일 관계는 중복할 수 없지만 같은 좌석의 과거 선점 관계는 보존할 수 있다")
    void relationKeepsPreviousAndNewHoldsForSameSeat() throws Exception {
        // given: @BeforeEach의 공연·선점·좌석을 사용하고 필요한 데이터를 준비한다.
        execute("INSERT INTO hold_seat VALUES (?, ?)", holdId, seatId);

        // when & then: SQL을 실행해 허용 여부와 제약 위반을 검증한다.
        fails("23505", "INSERT INTO hold_seat VALUES (?, ?)", holdId, seatId);
        execute("INSERT INTO hold_seat VALUES (?, ?)", newHold("user-b"), seatId);
        fails("23503", "INSERT INTO hold_seat VALUES (?, -1)", holdId);

        // then: 결과와 DB 상태를 검증한다.
        assertEquals(2, id("SELECT count(*) FROM hold_seat WHERE performance_seat_id = ?", seatId));
    }

    @Test
    @DisplayName("만료 시각은 생성 이후여야 하며 만료 후 확정 시각을 저장하고 취소 후에도 보존할 수 있다")
    void expiryMustFollowCreationButConfirmationMayBeLate() throws Exception {
        // given: @BeforeEach의 공연·선점·좌석을 사용하고 필요한 데이터를 준비한다.

        // when & then: SQL을 실행해 허용 여부와 제약 위반을 검증한다.
        fails("23514", "UPDATE seat_hold SET expires_at = created_at WHERE id = ?", holdId);
        fails("23514", "UPDATE seat_hold SET expires_at = created_at - interval '1 second' WHERE id = ?", holdId);
        fails("23514", "UPDATE seat_hold SET status = 'UNKNOWN' WHERE id = ?", holdId);
        execute("UPDATE seat_hold SET status = 'CONFIRMED', confirmed_at = expires_at + interval '1 second' "
                + "WHERE id = ?", holdId);
        execute("UPDATE seat_hold SET status = 'CANCELLED' WHERE id = ?", holdId);

        // then: 결과와 DB 상태를 검증한다.
        assertEquals(1, id("SELECT count(*) FROM seat_hold WHERE id = ? AND confirmed_at IS NOT NULL", holdId));
    }

    @Test
    @DisplayName("요청 키는 사용자별로 유일하며 요청 내용은 NULL이 아닌 유효한 JSON이어야 한다")
    void requestKeyIsScopedToUserAndPayloadMustBeJson() throws Exception {
        // given: @BeforeEach의 공연·선점·좌석을 사용하고 필요한 데이터를 준비한다.
        request("user-a", "key-1");

        // when & then: SQL을 실행해 허용 여부와 제약 위반을 검증한다.
        fails("23505", "INSERT INTO hold_request(user_id, idempotency_key, request_payload, status, created_at) "
                + "VALUES ('user-a', 'key-1', '{}', 'PROCESSING', now())");
        request("user-b", "key-1");
        fails("22P02", "UPDATE hold_request SET request_payload = 'invalid json' WHERE user_id = 'user-a'");
        fails("23502", "UPDATE hold_request SET request_payload = NULL WHERE user_id = 'user-a'");
    }

    @Test
    @DisplayName("처리 중인 요청에는 선점 ID와 거절 정보 및 완료 시각을 저장할 수 없다")
    void processingRequestCannotContainFinalResult() throws Exception {
        // given: @BeforeEach의 공연·선점·좌석을 사용하고 필요한 데이터를 준비한다.
        request("user-a", "key-1");

        // when & then: SQL을 실행해 허용 여부와 제약 위반을 검증한다.
        fails("23514", "UPDATE hold_request SET hold_id = ?", holdId);
        fails("23514", "UPDATE hold_request SET rejection_code = 'SEAT_UNAVAILABLE'");
        fails("23514", "UPDATE hold_request SET rejection_details = '{}'");
        fails("23514", "UPDATE hold_request SET completed_at = now()");
        fails("23514", "UPDATE hold_request SET status = 'UNKNOWN'");
    }

    @Test
    @DisplayName("성공한 요청에는 유효한 선점 ID와 완료 시각이 필수이며 거절 정보는 없어야 한다")
    void successfulRequestRequiresHoldAndCompletionWithoutRejection() throws Exception {
        // given: @BeforeEach의 공연·선점·좌석을 사용하고 필요한 데이터를 준비한다.
        request("user-a", "key-1");

        // when & then: SQL을 실행해 허용 여부와 제약 위반을 검증한다.
        fails("23514", "UPDATE hold_request SET status = 'SUCCEEDED', completed_at = now()");
        fails("23514", "UPDATE hold_request SET status = 'SUCCEEDED', hold_id = ?", holdId);
        execute("UPDATE hold_request SET status = 'SUCCEEDED', hold_id = ?, completed_at = now()", holdId);
        fails("23514", "UPDATE hold_request SET rejection_code = 'SEAT_UNAVAILABLE'");
        fails("23514", "UPDATE hold_request SET rejection_details = '{}'");
        fails("23503", "UPDATE hold_request SET hold_id = -1");
    }

    @Test
    @DisplayName("거절된 요청에는 거절 코드와 완료 시각이 필수이며 선점 ID는 없어야 한다")
    void rejectedRequestRequiresReasonAndCompletionWithoutHold() throws Exception {
        // given: @BeforeEach의 공연·선점·좌석을 사용하고 필요한 데이터를 준비한다.
        request("user-a", "key-1");

        // when & then: SQL을 실행해 허용 여부와 제약 위반을 검증한다.
        fails("23514", "UPDATE hold_request SET status = 'REJECTED', completed_at = now()");
        fails("23514", "UPDATE hold_request SET status = 'REJECTED', rejection_code = 'SEAT_UNAVAILABLE'");
        execute("UPDATE hold_request SET status = 'REJECTED', rejection_code = 'SEAT_UNAVAILABLE', completed_at = now()");
        execute("UPDATE hold_request SET rejection_details = '{\"seatIds\":[1,2]}'");
        fails("23514", "UPDATE hold_request SET hold_id = ?", holdId);
    }

    @Test
    @DisplayName("선점당 결제는 최대 하나이며 결제 상태는 PENDING과 APPROVED 및 CANCELLED만 허용한다")
    void paymentIsOptionalButLimitedToOnePerHold() throws Exception {
        // given: @BeforeEach의 공연·선점·좌석을 사용하고 필요한 데이터를 준비한다.
        assertEquals(0, id("SELECT count(*) FROM payment WHERE hold_id = ?", holdId));

        // when: 검증 대상 데이터를 저장·변경하거나 조회한다.
        execute("INSERT INTO payment(hold_id, status, created_at, updated_at) VALUES (?, 'PENDING', now(), now())", holdId);

        // when & then: 제약 위반 SQL을 실행하고 예상 SQLState를 확인한다.
        fails("23505", "INSERT INTO payment(hold_id, status, created_at, updated_at) VALUES (?, 'PENDING', now(), now())", holdId);
        fails("23503", "INSERT INTO payment(hold_id, status, created_at, updated_at) VALUES (-1, 'PENDING', now(), now())");
        fails("23514", "UPDATE payment SET status = 'UNKNOWN'");
        execute("UPDATE payment SET status = 'APPROVED'");
        execute("UPDATE payment SET status = 'CANCELLED'");
    }

    @Test
    @DisplayName("시간대 오프셋이 있는 시각을 저장해도 같은 실제 시각과 마이크로초 정밀도가 보존된다")
    void timestampPreservesMicrosecondsAndInstantAcrossOffsets() throws Exception {
        // given: @BeforeEach의 공연·선점·좌석을 사용하고 필요한 데이터를 준비한다.
        var supplied = OffsetDateTime.parse("2026-10-03T12:00:00.123456+09:00");

        // when: 검증 대상 데이터를 저장·변경하거나 조회한다.
        execute("UPDATE seat_hold SET created_at = ?, expires_at = ?, updated_at = ? WHERE id = ?",
                supplied, supplied.plusMinutes(5), supplied, holdId);
        try (var statement = connection.prepareStatement("SELECT created_at FROM seat_hold WHERE id = ?")) {
            statement.setLong(1, holdId);
            try (var result = statement.executeQuery()) {

                // then: 결과와 DB 상태를 검증한다.
                assertTrue(result.next());
                assertEquals(Instant.parse("2026-10-03T03:00:00.123456Z"),
                        result.getObject(1, OffsetDateTime.class).toInstant());
            }
        }
    }

    @Test
    @DisplayName("이벤트 종류·결과·사유 64개 조합 중 명세의 9개 조합만 허용하고 필수 사유의 NULL을 거절한다")
    void eventResultReasonMatrixMatchesSpecification() throws Exception {
        // given: @BeforeEach의 공연·선점·좌석을 사용하고 필요한 데이터를 준비한다.
        long paymentId = newPayment(holdId);
        var allowed = List.of(
                "APPROVED/HOLD_CONFIRMED/null", "APPROVED/HOLD_CONFIRMED/LATE_CONFIRMATION",
                "APPROVED/FOLLOW_UP_REQUIRED/USER_CANCELLED",
                "APPROVED/FOLLOW_UP_REQUIRED/LATE_APPROVAL_WINDOW_EXCEEDED",
                "APPROVED/FOLLOW_UP_REQUIRED/SEAT_UNAVAILABLE",
                "CANCELLED/PAYMENT_CANCELLED/null",
                "APPROVED/NO_CHANGE/ALREADY_CANCELLED", "CANCELLED/NO_CHANGE/ALREADY_CANCELLED",
                "APPROVED/NO_CHANGE/ALREADY_APPROVED");
        String[] reasons = {null, "LATE_CONFIRMATION", "USER_CANCELLED", "LATE_APPROVAL_WINDOW_EXCEEDED",
                "SEAT_UNAVAILABLE", "ALREADY_CANCELLED", "ALREADY_APPROVED", "UNKNOWN"};

        // when: 검증 대상 데이터를 저장·변경하거나 조회한다.
        for (String type : List.of("APPROVED", "CANCELLED")) {
            for (String result : List.of("HOLD_CONFIRMED", "FOLLOW_UP_REQUIRED", "PAYMENT_CANCELLED", "NO_CHANGE")) {
                for (String reason : reasons) {
                    String key = type + "/" + result + "/" + reason;
                    if (allowed.contains(key)) {
                        execute(INSERT_EVENT, key, paymentId, holdId, type, result, reason);
                    } else {

                        // when & then: 제약 위반 SQL을 실행하고 예상 SQLState를 확인한다.
                        fails("23514", INSERT_EVENT, key, paymentId, holdId, type, result, reason);
                    }
                }
            }
        }

        // then: 결과와 DB 상태를 검증한다.
        assertEquals(9, id("SELECT count(*) FROM payment_event"));
    }

    @Test
    @DisplayName("결제 이벤트는 필수 컬럼의 NULL과 정의하지 않은 종류·결과를 거절한다")
    void eventRequiredFieldsAndEnumsAreEnforced() throws Exception {
        // given: @BeforeEach의 공연·선점·좌석을 사용하고 필요한 데이터를 준비한다.
        execute(INSERT_EVENT, "event-1", newPayment(holdId), holdId, "APPROVED", "HOLD_CONFIRMED", null);

        // when & then: SQL을 실행해 허용 여부와 제약 위반을 검증한다.
        for (String column : List.of("event_id", "payment_id", "hold_id", "event_type",
                "occurred_at", "received_at", "processed_at", "processing_result")) {
            fails("23502", "UPDATE payment_event SET " + column + " = NULL");
        }
        fails("23514", "UPDATE payment_event SET event_type = 'UNKNOWN'");
        fails("23514", "UPDATE payment_event SET processing_result = 'UNKNOWN'");
    }

    @Test
    @DisplayName("같은 이벤트 ID는 거절하지만 다른 ID의 동일 결제·종류 반복 이력은 저장할 수 있다")
    void eventIdIsUniqueWithoutRestrictingRepeatedPaymentEvents() throws Exception {
        // given: @BeforeEach의 공연·선점·좌석을 사용하고 필요한 데이터를 준비한다.
        long paymentId = newPayment(holdId);
        execute(INSERT_EVENT, "first", paymentId, holdId, "APPROVED", "HOLD_CONFIRMED", null);

        // when & then: SQL을 실행해 허용 여부와 제약 위반을 검증한다.
        fails("23505", INSERT_EVENT, "first", paymentId, holdId, "APPROVED", "HOLD_CONFIRMED", null);
        fails("23505", INSERT_EVENT, "first", paymentId, holdId, "CANCELLED", "PAYMENT_CANCELLED", null);
        execute(INSERT_EVENT, "repeat", paymentId, holdId, "APPROVED", "NO_CHANGE", "ALREADY_APPROVED");
        execute(INSERT_EVENT, "cancel", paymentId, holdId, "CANCELLED", "PAYMENT_CANCELLED", null);

        // then: 결과와 DB 상태를 검증한다.
        assertEquals(3, id("SELECT count(*) FROM payment_event WHERE payment_id = ?", paymentId));
    }

    @Test
    @DisplayName("결제 이벤트는 존재하지 않는 결제·선점을 참조할 수 없고 부모 삭제로 연쇄 삭제되지 않는다")
    void eventForeignKeysRejectMissingParentsAndPreventCascadingDeletion() throws Exception {
        // given: @BeforeEach의 공연·선점·좌석을 사용하고 필요한 데이터를 준비한다.
        long paymentId = newPayment(holdId);

        // when & then: SQL을 실행해 허용 여부와 제약 위반을 검증한다.
        fails("23503", INSERT_EVENT, "missing-payment", -1L, holdId, "APPROVED", "HOLD_CONFIRMED", null);
        fails("23503", INSERT_EVENT, "missing-hold", paymentId, -1L, "APPROVED", "HOLD_CONFIRMED", null);
        execute(INSERT_EVENT, "valid", paymentId, holdId, "APPROVED", "HOLD_CONFIRMED", null);
        fails("23503", "DELETE FROM payment WHERE id = ?", paymentId);
        fails("23503", "DELETE FROM seat_hold WHERE id = ?", holdId);

        // then: 결과와 DB 상태를 검증한다.
        assertEquals(1, id("SELECT count(*) FROM payment_event"));
    }

    @Test
    @DisplayName("제공자 발생 시각이 수신·처리보다 늦어도 저장하며 세 이벤트 시각의 마이크로초를 보존한다")
    void eventTimesAllowClockSkewAndPreservePrecision() throws Exception {
        // given: @BeforeEach의 공연·선점·좌석을 사용하고 필요한 데이터를 준비한다.
        execute(INSERT_EVENT, "clock-skew", newPayment(holdId), holdId, "APPROVED", "HOLD_CONFIRMED", null);
        var occurred = OffsetDateTime.parse("2026-10-03T12:00:03.123456+09:00");
        var received = occurred.minusSeconds(2);
        var processed = occurred.minusSeconds(1);

        // when: 검증 대상 데이터를 저장·변경하거나 조회한다.
        execute("UPDATE payment_event SET occurred_at = ?, received_at = ?, processed_at = ?",
                occurred, received, processed);
        try (var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT occurred_at, received_at, processed_at FROM payment_event")) {

            // then: 결과와 DB 상태를 검증한다.
            assertTrue(result.next());
            assertEquals(occurred.toInstant(), result.getObject(1, OffsetDateTime.class).toInstant());
            assertEquals(received.toInstant(), result.getObject(2, OffsetDateTime.class).toInstant());
            assertEquals(processed.toInstant(), result.getObject(3, OffsetDateTime.class).toInstant());
        }
    }

    @Test
    @DisplayName("후속 조치의 상태·요청 시각·완료 시각 12개 조합 중 명세의 4개 조합만 허용한다")
    void followUpStateTimestampMatrixMatchesSpecification() throws Exception {
        // given: @BeforeEach의 공연·선점·좌석을 사용하고 필요한 데이터를 준비한다.
        var time = OffsetDateTime.parse("2026-10-03T03:00:00.123456Z");
        for (String status : List.of("REQUIRED", "REQUESTED", "COMPLETED")) {
            for (boolean requested : List.of(false, true)) {
                for (boolean completed : List.of(false, true)) {
                    String eventId = status + "/" + requested + "/" + completed;
                    long paymentId = newPayment(newHold(eventId));
                    followUpSource(eventId, paymentId, "SEAT_UNAVAILABLE");
                    boolean valid = switch (status) {
                        case "REQUIRED" -> !requested && !completed;
                        case "REQUESTED" -> requested && !completed;
                        default -> completed;
                    };
                    Object[] values = {paymentId, eventId, "SEAT_UNAVAILABLE", status,
                            requested ? time : null, completed ? time : null};

                    // when: 검증 대상 데이터를 저장·변경하거나 조회한다.
                    if (valid) {
                        execute(INSERT_FOLLOW_UP, values);
                    } else {

                        // when & then: 제약 위반 SQL을 실행하고 예상 SQLState를 확인한다.
                        fails("23514", INSERT_FOLLOW_UP, values);
                    }
                }
            }
        }

        // then: 결과와 DB 상태를 검증한다.
        assertEquals(4, id("SELECT count(*) FROM payment_follow_up"));
    }

    @Test
    @DisplayName("후속 조치는 세 확정 불가 사유를 허용하고 필수값 NULL·알 수 없는 사유·상태를 거절한다")
    void followUpRequiredFieldsReasonsAndStatusAreEnforced() throws Exception {
        // given: @BeforeEach의 공연·선점·좌석을 사용하고 필요한 데이터를 준비한다.
        for (String reason : List.of("USER_CANCELLED", "LATE_APPROVAL_WINDOW_EXCEEDED", "SEAT_UNAVAILABLE")) {
            long paymentId = newPayment(newHold(reason));
            followUpSource(reason, paymentId, reason);

            // when: 검증 대상 데이터를 저장·변경하거나 조회한다.
            execute(INSERT_FOLLOW_UP, paymentId, reason, reason, "REQUIRED", null, null);
        }

        // then: 결과와 DB 상태를 검증한다.
        assertEquals(3, id("SELECT count(*) FROM payment_follow_up"));
        for (String column : List.of("payment_id", "source_event_id", "reason_code", "status", "created_at", "updated_at")) {

            // when & then: 제약 위반 SQL을 실행하고 예상 SQLState를 확인한다.
            fails("23502", "UPDATE payment_follow_up SET " + column + " = NULL");
        }
        fails("23514", "UPDATE payment_follow_up SET reason_code = 'LATE_CONFIRMATION'");
        fails("23514", "UPDATE payment_follow_up SET status = 'UNKNOWN'");
    }

    @Test
    @DisplayName("후속 조치는 결제당 최대 하나이며 결제와 원인 이벤트는 존재해야 한다")
    void followUpIsUniquePerPaymentAndRequiresExistingReferences() throws Exception {
        // given: @BeforeEach의 공연·선점·좌석을 사용하고 필요한 데이터를 준비한다.
        long paymentId = newPayment(holdId);
        followUpSource("source", paymentId, "USER_CANCELLED");
        execute(INSERT_FOLLOW_UP, paymentId, "source", "USER_CANCELLED", "REQUIRED", null, null);

        // when & then: SQL을 실행해 허용 여부와 제약 위반을 검증한다.
        fails("23505", INSERT_FOLLOW_UP, paymentId, "source", "USER_CANCELLED", "REQUIRED", null, null);
        fails("23503", INSERT_FOLLOW_UP, -1L, "source", "USER_CANCELLED", "REQUIRED", null, null);
        long otherPayment = newPayment(newHold("other"));
        fails("23503", INSERT_FOLLOW_UP, otherPayment, "missing", "USER_CANCELLED", "REQUIRED", null, null);
    }

    @Test
    @DisplayName("후속 조치가 참조하는 원인 이벤트와 결제를 삭제해 이력을 연쇄 삭제할 수 없다")
    void followUpReferencesPreventCascadingDeletion() throws Exception {
        // given: @BeforeEach의 공연·선점·좌석을 사용하고 필요한 데이터를 준비한다.
        long paymentId = newPayment(holdId);
        followUpSource("source", paymentId, "USER_CANCELLED");
        execute(INSERT_FOLLOW_UP, paymentId, "source", "USER_CANCELLED", "REQUIRED", null, null);

        // when & then: SQL을 실행해 허용 여부와 제약 위반을 검증한다.
        fails("23503", "DELETE FROM payment_event WHERE event_id = 'source'");
        fails("23503", "DELETE FROM payment WHERE id = ?", paymentId);

        // then: 결과와 DB 상태를 검증한다.
        assertEquals(1, id("SELECT count(*) FROM payment_follow_up"));
        assertEquals(1, id("SELECT count(*) FROM payment_event"));
    }

    @Test
    @DisplayName("요청 시각 없이 후속 조치를 완료로 저장하고 원인과 사유 및 마이크로초 시각을 유지할 수 있다")
    void followUpCanCompleteDirectlyAndPreserveSourceAndPrecision() throws Exception {
        // given: @BeforeEach의 공연·선점·좌석을 사용하고 필요한 데이터를 준비한다.
        long paymentId = newPayment(holdId);
        followUpSource("source", paymentId, "USER_CANCELLED");
        execute(INSERT_FOLLOW_UP, paymentId, "source", "USER_CANCELLED", "REQUIRED", null, null);
        var time = OffsetDateTime.parse("2026-10-03T12:00:00.123456+09:00");

        // when: 검증 대상 데이터를 저장·변경하거나 조회한다.
        execute("UPDATE payment_follow_up SET created_at = ?, updated_at = ?, completed_at = ?, status = 'COMPLETED'",
                time, time, time);

        // then: 결과와 DB 상태를 검증한다.
        assertEquals(1, id("SELECT count(*) FROM payment_follow_up WHERE source_event_id = 'source' "
                + "AND reason_code = 'USER_CANCELLED' AND requested_at IS NULL AND status = 'COMPLETED'"));
        try (var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT created_at, updated_at, completed_at FROM payment_follow_up")) {
            assertTrue(result.next());
            for (int column = 1; column <= 3; column++) {
                assertEquals(time.toInstant(), result.getObject(column, OffsetDateTime.class).toInstant());
            }
        }
    }

    private long newPayment(long hold) throws SQLException {
        return id("INSERT INTO payment(hold_id, status, created_at, updated_at) "
                + "VALUES (?, 'PENDING', now(), now()) RETURNING id", hold);
    }

    private void followUpSource(String eventId, long paymentId, String reason) throws SQLException {
        long hold = id("SELECT hold_id FROM payment WHERE id = ?", paymentId);
        execute(INSERT_EVENT, eventId, paymentId, hold, "APPROVED", "FOLLOW_UP_REQUIRED", reason);
    }

    private long newHold(String user) throws SQLException {
        return id("INSERT INTO seat_hold(user_id, status, created_at, expires_at, updated_at) "
                + "VALUES (?, 'HELD', now(), now() + interval '5 minutes', now()) RETURNING id", user);
    }

    private void request(String user, String key) throws SQLException {
        execute("INSERT INTO hold_request(user_id, idempotency_key, request_payload, status, created_at) "
                + "VALUES (?, ?, '{\"performanceId\":1,\"seatIds\":[1]}', 'PROCESSING', now())", user, key);
    }

    private void execute(String sql, Object... parameters) throws SQLException {
        try (var statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            statement.executeUpdate();
        }
    }

    private long id(String sql, Object... parameters) throws SQLException {
        try (var statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            try (var result = statement.executeQuery()) {
                assertTrue(result.next());
                return result.getLong(1);
            }
        }
    }

    private void fails(String sqlState, String sql, Object... parameters) throws SQLException {
        // given: 실패한 SQL만 되돌릴 저장점을 만든다.
        var savepoint = connection.setSavepoint();
        try {
            String context = sql + " " + Arrays.toString(parameters);
            // when: 제약 위반 SQL을 실행해 발생한 예외를 받는다.
            var exception = assertThrows(SQLException.class, () -> execute(sql, parameters), context);

            // then: 예상한 제약 위반인지 SQLState로 검증한다.
            assertEquals(sqlState, exception.getSQLState(), context);
        } finally {
            connection.rollback(savepoint);
            connection.releaseSavepoint(savepoint);
        }
    }
}
