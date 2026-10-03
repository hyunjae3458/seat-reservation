package org.example.seatreservation.hold;

import java.sql.Connection;
import jakarta.persistence.EntityManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.example.seatreservation.hold.entity.SeatHold;
import org.example.seatreservation.holdrequest.entity.HoldRequest;
import org.example.seatreservation.holdrequest.entity.HoldRequestId;
import org.example.seatreservation.holdrequest.enums.RequestStatus;
import org.example.seatreservation.holdseat.entity.HoldSeat;
import org.example.seatreservation.holdseat.entity.HoldSeatId;
import org.example.seatreservation.performanceseat.entity.PerformanceSeat;
import org.example.seatreservation.performanceseat.enums.SeatStatus;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import tools.jackson.databind.ObjectMapper;

import org.example.seatreservation.hold.service.HoldService;
import org.example.seatreservation.hold.config.HoldProperties;
import org.example.seatreservation.hold.repository.HoldRepository;
import org.example.seatreservation.holdrequest.repository.HoldRequestRepository;
import org.example.seatreservation.performance.repository.PerformanceRepository;
import org.example.seatreservation.performanceseat.repository.PerformanceSeatRepository;
import org.example.seatreservation.holdseat.repository.HoldSeatRepository;
import org.example.seatreservation.common.persistence.DatabaseOperations;
import org.example.seatreservation.common.exception.ApiException;
import org.example.seatreservation.hold.dto.CreateHoldRequest;
import org.example.seatreservation.hold.dto.HoldResponse;
import org.example.seatreservation.holdrequest.dto.HoldRequestPayload;
import org.example.seatreservation.hold.dto.HoldResult;
import org.example.seatreservation.common.exception.ErrorCode;
import org.example.seatreservation.hold.enums.HoldStatus;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.reset;
import org.example.seatreservation.hold.service.HoldCancellationService;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 실제 PostgreSQL의 고유 스키마에서 선점 HTTP 동작·트랜잭션·동시 요청 정합성을 검증한다. */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("HOLD-01·02 실제 PostgreSQL 선점 API와 동시성 검증")
class HoldIntegrationTests {
    private static final String SCHEMA = "hold01_test_" + UUID.randomUUID().toString().replace("-", "");

    /** HTTP 요청과 병렬 작업을 포함한 모든 테스트 연결이 실행별 고유 스키마를 사용하게 한다. */
    @DynamicPropertySource
    static void isolatedConnections(DynamicPropertyRegistry registry) {
        // 서버 요청과 병렬 작업의 모든 연결이 이 실행 소유 스키마만 사용한다.
        registry.add("spring.datasource.hikari.connection-init-sql", () -> "SET search_path TO " + SCHEMA);
    }

    @Autowired org.springframework.beans.factory.config.AutowireCapableBeanFactory autowireCapableBeanFactory;
    @Autowired EntityManager entityManager;
    @Autowired DataSource dataSource;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired HoldService holdService;
    @Autowired HoldCancellationService holdCancellationService;
    @Autowired HoldProperties holdProperties;
    @Autowired JpaTransactionManager jpaTransactionManager;
    @Autowired HoldRepository holdRepository;
    @Autowired HoldRequestRepository holdRequestRepository;
    @Autowired PerformanceRepository performanceRepository;
    @Autowired HoldSeatRepository holdSeatRepository;
    @MockitoSpyBean PerformanceSeatRepository performanceSeatRepository;
    @MockitoSpyBean DatabaseOperations databaseOperations;

    private long performance;
    private long a;
    private long b;
    private long c;
    private ExecutorService workers;

    /** 이번 테스트 실행의 스키마만 생성하고 단일 schema.sql을 적용한다. */
    @BeforeAll
    void createOnlyOwnedSchema() throws Exception {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + SCHEMA);
            connection.setSchema(SCHEMA);
            new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).populate(connection);
        }
    }

    /** 이 클래스가 생성한 스키마만 제거한다. */
    @AfterAll
    void removeOnlyOwnedSchema() throws Exception {
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA " + SCHEMA + " CASCADE");
        }
    }

    /** 독립적인 공연·좌석과 기본 설정 및 병렬 실행기를 준비한다. */
    @BeforeEach
    void fixtures() {
        assertEquals(SCHEMA, jdbcTemplate.queryForObject("SELECT current_schema()", String.class));
        performance = id("INSERT INTO performance(name) VALUES ('HOLD-01') RETURNING id");
        a = seat(performance, "A1");
        b = seat(performance, "A2");
        c = seat(performance, "A3");
        holdProperties.setHoldDuration(Duration.ofMinutes(5));
        holdProperties.setLockWait(Duration.ofSeconds(3));
        workers = Executors.newFixedThreadPool(6);
    }

    /** 병렬 작업 종료를 확인한 뒤 이번 실행 스키마의 테스트 행과 모의 동작만 정리한다. */
    @AfterEach
    void cleanOnlyOwnedData() throws Exception {
        workers.shutdownNow();
        assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
        reset(performanceSeatRepository, databaseOperations);
        assertEquals(SCHEMA, jdbcTemplate.queryForObject("SELECT current_schema()", String.class));
        jdbcTemplate.execute("TRUNCATE " + SCHEMA + ".performance, " + SCHEMA + ".seat_hold, "
                + SCHEMA + ".hold_request, " + SCHEMA + ".performance_seat, " + SCHEMA + ".hold_seat, "
                + SCHEMA + ".payment, " + SCHEMA + ".payment_event, " + SCHEMA + ".payment_follow_up");
    }

    /** 여러 좌석을 한 선점으로 생성하고 같은 키의 순서만 다른 재전송에는 기존 결과를 반환한다. */
    @Test
    @DisplayName("여러 좌석을 한 선점으로 생성하고 같은 키의 순서만 다른 재전송에는 기존 결과를 반환한다")
    void createAndReplayThroughHttp() throws Exception {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.

        // when: 여러 좌석의 선점 요청을 전송한다.
        var response = mockMvc.perform(postHold("user", "key", List.of(b, a)))
                // then: 생성 응답의 상태와 좌석을 검증한다.
                .andExpect(status().isCreated()).andExpect(jsonPath("$.status").value("HELD"))
                .andExpect(jsonPath("$.seatIds[0]").value(a)).andReturn().getResponse().getContentAsString();
        var first = objectMapper.readValue(response, HoldResponse.class);

        // then: 결과와 DB 상태를 검증한다.
        assertTrue(first.expiresAt().toString().endsWith("Z"));

        // when & then: 다음 상태 전이·조회 또는 재요청을 실행한다.
        mockMvc.perform(postHold("user", "key", List.of(a, b))).andExpect(status().isOk())
                .andExpect(content().json(response));

        // then: 결과와 DB 상태를 검증한다.
        assertEquals(1, count("seat_hold"));
        assertEquals(2, count("hold_seat"));
        assertEquals(1, count("hold_request"));
        assertEquals(0, count("payment"));
        assertEquals(2, number("SELECT count(*) FROM performance_seat WHERE current_hold_id = ?", first.holdId()));
        assertEquals(Duration.ofMinutes(5), Duration.between(time("created_at", first.holdId()), first.expiresAt()));
        assertEquals(0, first.expiresAt().getNano() % 1000);
        assertEquals("SUCCEEDED", jdbcTemplate.queryForObject("SELECT status FROM hold_request", String.class));
    }

    /** 저장된 JSON의 공백과 필드 및 좌석 순서가 달라도 같은 요청이며 만료·취소·확정의 현재 상태를 반환한다. */
    @Test
    @DisplayName("저장된 JSON의 공백과 필드 및 좌석 순서가 달라도 같은 요청이며 만료·취소·확정의 현재 상태를 반환한다")
    void replayReadsSemanticPayloadAndCurrentStateWithoutExtension() {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.
        var first = create("user", "key", a, b).hold();
        jdbcTemplate.update("UPDATE hold_request SET request_payload = CAST(? AS json)",
                "{ \"seatIds\" : [" + b + "," + a + "], \"performanceId\" : " + performance + " }");

        // when & then: 좌석 순서만 바꾼 재요청의 결과를 확인한다.
        assertEquals(first, create("user", "key", b, a).hold());

        // when: 다음 상태 전이·조회 또는 재요청을 실행한다.
        jdbcTemplate.update("UPDATE seat_hold SET created_at = now() - interval '2 days', expires_at = now() - interval '1 day' WHERE id = ?", first.holdId());
        Instant originalExpiry = time("expires_at", first.holdId());

        // when & then: 요청을 실행하고 결과를 확인한다.
        assertEquals(HoldStatus.EXPIRED, create("user", "key", a, b).hold().status());
        assertEquals("HELD", jdbcTemplate.queryForObject("SELECT status FROM seat_hold", String.class));
        for (String state : List.of("CANCELLED", "CONFIRMED")) {
            // given: 기존 선점을 취소 또는 확정 상태로 변경한다.
            jdbcTemplate.update("UPDATE seat_hold SET status = ? WHERE id = ?", state, first.holdId());

            // when: 다음 상태 전이·조회 또는 재요청을 실행한다.
            var replay = create("user", "key", b, a);

            // then: 결과와 DB 상태를 검증한다.
            assertEquals(HoldStatus.valueOf(state), replay.hold().status());
            assertEquals(originalExpiry, replay.hold().expiresAt());
        }
        assertEquals("SUCCEEDED", jdbcTemplate.queryForObject("SELECT status FROM hold_request", String.class));
        assertEquals(1, count("seat_hold"));
    }

    /** 같은 키의 다른 내용은 409로 거절하고 다른 사용자의 같은 키는 별개 요청으로 처리한다. */
    @Test
    @DisplayName("같은 키의 다른 내용은 409로 거절하고 다른 사용자의 같은 키는 별개 요청으로 처리한다")
    void keyScopeAndConflict() throws Exception {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.
        var first = create("user-a", "key", a);

        // when & then: 같은 키에 다른 좌석을 요청하고 충돌 응답을 확인한다.
        mockMvc.perform(postHold("user-a", "key", List.of(b))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));

        // when & then: 요청을 실행하고 결과를 확인한다.
        assertEquals(first.hold(), create("user-a", "key", a).hold());
        assertNotNull(create("user-b", "key", b).hold());
        assertEquals(2, count("seat_hold"));
        assertEquals(2, count("hold_request"));
    }

    /** 일부 좌석이 불가하면 나머지도 변경하지 않고 거절 결과를 저장해 좌석이 비어도 재사용한다. */
    @Test
    @DisplayName("일부 좌석이 불가하면 나머지도 변경하지 않고 거절 결과를 저장해 좌석이 비어도 재사용한다")
    void businessRejectionIsAtomicAndDurable() throws Exception {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.
        create("owner", "first", b);

        // when & then: 이미 선점된 좌석을 포함해 요청하고 거절 응답을 확인한다.
        mockMvc.perform(postHold("other", "rejected", List.of(a, b))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("SEAT_UNAVAILABLE"));

        // then: 결과와 DB 상태를 검증한다.
        assertEquals("AVAILABLE", seatState(a));
        assertEquals(1, count("seat_hold"));
        assertEquals(1, count("hold_seat"));

        // when: 다음 상태 전이·조회 또는 재요청을 실행한다.
        jdbcTemplate.update("UPDATE performance_seat SET status = 'AVAILABLE', current_hold_id = NULL WHERE id = ?", b);

        // when & then: 요청을 실행하고 결과를 확인한다.
        assertEquals(ErrorCode.SEAT_UNAVAILABLE, create("other", "rejected", a, b).error());
        assertEquals(1, count("seat_hold"));
        assertNotNull(create("other", "new-key", a, b).hold());
        assertEquals("REJECTED", jdbcTemplate.queryForObject("SELECT status FROM hold_request WHERE idempotency_key = 'rejected'", String.class));
    }

    /** 공연·좌석 부재와 다른 공연 좌석은 업무 거절로 저장하며 어떤 좌석도 부분 선점하지 않는다. */
    @Test
    @DisplayName("공연·좌석 부재와 다른 공연 좌석은 업무 거절로 저장하며 어떤 좌석도 부분 선점하지 않는다")
    void invalidTargetsAreRecordedBusinessRejections() {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.

        // when & then: 존재하지 않는 공연과 좌석 요청의 거절 결과를 확인한다.
        assertEquals(ErrorCode.PERFORMANCE_NOT_FOUND, holdService.create("user", "missing-performance", new CreateHoldRequest(Long.MAX_VALUE, List.of(a))).error());

        // when & then: 요청을 실행하고 결과를 확인한다.
        assertEquals(ErrorCode.SEAT_NOT_FOUND, create("user", "missing-seat", a, Long.MAX_VALUE).error());
        long otherPerformance = id("INSERT INTO performance(name) VALUES ('other') RETURNING id");
        long otherSeat = seat(otherPerformance, "B1");
        assertEquals(ErrorCode.SEAT_PERFORMANCE_MISMATCH, create("user", "wrong-performance", a, otherSeat).error());
        assertEquals(3, count("hold_request"));
        assertEquals(0, count("seat_hold"));
        assertEquals("AVAILABLE", seatState(a));
    }

    /** 헤더 누락·잘못된 JSON·빈 좌석·중복 좌석·유효하지 않은 ID는 400이며 요청 키를 점유하지 않는다. */
    @Test
    @DisplayName("헤더 누락·잘못된 JSON·빈 좌석·중복 좌석·유효하지 않은 ID는 400이며 요청 키를 점유하지 않는다")
    void invalidInputNeverReservesKey() throws Exception {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.

        // when & then: 잘못된 입력을 전송하고 거절 응답을 확인한다.
        mockMvc.perform(post("/holds").contentType("application/json").content("{}")).andExpect(status().isBadRequest());
        for (String body : List.of("{", "null", "{}", "{\"performanceId\":1,\"seatIds\":[]}",
                "{\"performanceId\":1,\"seatIds\":[null]}", "{\"performanceId\":-1,\"seatIds\":[1]}")) {

            // when & then: 다음 상태 전이·조회 또는 재요청을 실행한다.
            mockMvc.perform(post("/holds").header("X-User-Id", "user").header("Idempotency-Key", "key")
                    .contentType("application/json").content(body)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_REQUEST"));
        }

        // when & then: 다음 상태 전이·조회 또는 재요청을 실행한다.
        mockMvc.perform(postHold("user", "key", List.of(a, a))).andExpect(status().isBadRequest());

        // when & then: 다음 상태 전이·조회 또는 재요청을 실행한다.
        mockMvc.perform(postHold("user", "x".repeat(129), List.of(a))).andExpect(status().isBadRequest());

        // when & then: 요청을 실행하고 결과를 확인한다.
        assertThrows(ApiException.class, () -> create(" user", "key", a));
        assertEquals(0, count("hold_request"));
        assertNotNull(create("user", "key", a).hold());
    }

    /** 조회는 만료된 HELD를 가용으로 표시하고 SOLD는 유지하며 DB 상태를 변경하지 않는다. */
    @Test
    @DisplayName("조회는 만료된 HELD를 가용으로 표시하고 SOLD는 유지하며 DB 상태를 변경하지 않는다")
    void seatListingUsesEffectiveAvailability() throws Exception {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.
        long held = create("one", "a", a).hold().holdId();
        long sold = create("two", "b", b).hold().holdId();
        jdbcTemplate.update("UPDATE seat_hold SET created_at = now() - interval '2 days', expires_at = now() - interval '1 day'");
        jdbcTemplate.update("UPDATE seat_hold SET status = 'CONFIRMED' WHERE id = ?", sold);
        jdbcTemplate.update("UPDATE performance_seat SET status = 'SOLD' WHERE id = ?", b);

        // when & then: 좌석을 조회하고 유효 가용 상태를 확인한다.
        mockMvc.perform(get("/performances/{id}/seats", performance)).andExpect(status().isOk())
                .andExpect(jsonPath("$.seats[0].status").value("AVAILABLE"))
                .andExpect(jsonPath("$.seats[1].status").value("SOLD"))
                .andExpect(jsonPath("$.seats[2].status").value("AVAILABLE"));

        // then: 결과와 DB 상태를 검증한다.
        assertEquals("HELD", seatState(a));
        assertEquals(held, number("SELECT current_hold_id FROM performance_seat WHERE id = ?", a));
        assertEquals(ErrorCode.SEAT_UNAVAILABLE, create("new", "sold", b).error());

        // when & then: 다음 상태 전이·조회 또는 재요청을 실행한다.
        mockMvc.perform(get("/performances/{id}/seats", Long.MAX_VALUE)).andExpect(status().isNotFound());

        // when & then: 다음 상태 전이·조회 또는 재요청을 실행한다.
        mockMvc.perform(get("/performances/not-a-number/seats")).andExpect(status().isBadRequest());
    }

    /** 설정한 선점 기간을 적용하고 실제 서비스 트랜잭션은 READ COMMITTED로 실행한다. */
    @Test
    @DisplayName("설정한 선점 기간을 적용하고 실제 서비스 트랜잭션은 READ COMMITTED로 실행한다")
    void configuredDurationAndIsolation() {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.
        holdProperties.setHoldDuration(Duration.ofSeconds(45));
        doAnswer(invocation -> {
            assertEquals("read committed", jdbcTemplate.queryForObject("SHOW transaction_isolation", String.class));
            assertEquals("3s", jdbcTemplate.queryForObject("SHOW lock_timeout", String.class));
            return invocation.callRealMethod();
        }).when(databaseOperations).now();

        // when: 설정된 기간으로 선점을 생성한다.
        var hold = create("user", "key", a).hold();

        // then: 결과와 DB 상태를 검증한다.
        assertEquals(Duration.ofSeconds(45), Duration.between(time("created_at", hold.holdId()), hold.expiresAt()));
    }

    /** 서로 다른 서비스 인스턴스의 동시 다중 좌석 경쟁에서도 하나만 성공하고 부분 선점과 교착이 없다. */
    @Test
    @DisplayName("서로 다른 서비스 인스턴스의 동시 다중 좌석 경쟁에서도 하나만 성공하고 부분 선점과 교착이 없다")
    void competingRequestsHaveOneWinner() throws Exception {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.
        HoldService other = autowireCapableBeanFactory.createBean(HoldService.class);
        assertNotSame(holdService, other);

        // when: 서로 다른 서비스 인스턴스에서 동시에 선점을 요청한다.
        var results = race(6, index -> (index % 2 == 0 ? holdService : other).create("user-" + index, "key",
                new CreateHoldRequest(performance, index % 2 == 0 ? List.of(a, b) : List.of(b, a))));

        // then: 결과와 DB 상태를 검증한다.
        assertEquals(1, results.stream().filter(result -> result.hold() != null).count());
        assertEquals(5, results.stream().filter(result -> result.error() == ErrorCode.SEAT_UNAVAILABLE).count());
        assertEquals(1, count("seat_hold"));
        assertEquals(2, count("hold_seat"));
        assertEquals(1, number("SELECT count(DISTINCT current_hold_id) FROM performance_seat WHERE status = 'HELD'"));
        assertEquals(0, number("SELECT count(*) FROM hold_request WHERE status = 'PROCESSING'"));
    }

    /** 동시에 같은 사용자·키·내용을 보내면 요청과 선점을 하나만 만들고 모두 같은 ID를 받는다. */
    @Test
    @DisplayName("동시에 같은 사용자·키·내용을 보내면 요청과 선점을 하나만 만들고 모두 같은 ID를 받는다")
    void concurrentIdenticalKeysShareOneResult() throws Exception {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.

        // when: 같은 키와 내용으로 동시에 요청한다.
        var results = race(6, index -> create("user", "key", index % 2 == 0 ? new Long[]{a, b} : new Long[]{b, a}));

        // then: 결과와 DB 상태를 검증한다.
        assertTrue(results.stream().allMatch(result -> result.hold() != null));
        assertEquals(1, results.stream().map(result -> result.hold().holdId()).distinct().count());
        assertEquals(1, results.stream().filter(result -> !result.replayed()).count());
        assertEquals(1, count("seat_hold"));
        assertEquals(1, count("hold_request"));
    }

    /** 동시에 같은 키에 서로 다른 좌석을 보내면 한 요청만 생성하고 다른 요청은 내용 충돌로 거절한다. */
    @Test
    @DisplayName("동시에 같은 키에 서로 다른 좌석을 보내면 한 요청만 생성하고 다른 요청은 내용 충돌로 거절한다")
    void concurrentChangedPayloadCannotReuseKey() throws Exception {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.

        // when: 같은 키에 서로 다른 좌석을 동시에 요청한다.
        var results = race(2, index -> create("user", "key", index == 0 ? a : b));

        // then: 결과와 DB 상태를 검증한다.
        assertEquals(1, results.stream().filter(result -> result.hold() != null).count());
        assertEquals(1, results.stream().filter(result -> result.error() == ErrorCode.IDEMPOTENCY_KEY_REUSED).count());
        assertEquals(1, number("SELECT count(*) FROM performance_seat WHERE status = 'HELD'"));
        assertEquals(1, count("hold_request"));
    }

    /** 일부 좌석만 겹치는 동시 요청도 승자의 좌석 전체만 소유하며 패자의 나머지 좌석은 가용하다. */
    @Test
    @DisplayName("일부 좌석만 겹치는 동시 요청도 승자의 좌석 전체만 소유하며 패자의 나머지 좌석은 가용하다")
    void overlappingSetsNeverPartiallySucceed() throws Exception {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.

        // when: 일부 좌석이 겹치는 두 요청을 동시에 실행한다.
        var results = race(2, index -> create("user-" + index, "key", index == 0 ? new Long[]{a, b} : new Long[]{b, c}));

        // then: 결과와 DB 상태를 검증한다.
        assertEquals(1, results.stream().filter(result -> result.hold() != null).count());
        assertEquals(2, number("SELECT count(*) FROM performance_seat WHERE status = 'HELD'"));
        assertEquals(1, number("SELECT count(*) FROM performance_seat WHERE status = 'AVAILABLE'"));
        assertEquals(2, count("hold_seat"));
    }

    /** 같은 키의 첫 트랜잭션이 커밋할 때까지 기다린 뒤 기존 결과를 재사용한다. */
    @Test
    @DisplayName("같은 키의 첫 트랜잭션이 커밋할 때까지 기다린 뒤 기존 결과를 재사용한다")
    void pendingKeyWaitsForCommit() throws Exception {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.
        var transaction = jpaTransactionManager.getTransaction(new DefaultTransactionDefinition());
        Future<HoldResult> pending = null;
        HoldResult first;
        try {
            first = create("user", "key", a);
            int blocker = jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Integer.class);

            // when: 첫 요청이 커밋되기 전에 같은 키로 요청한다.
            pending = workers.submit(() -> create("user", "key", a));
            awaitBlockedBy(blocker);

            // then: 결과와 DB 상태를 검증한다.
            assertFalse(pending.isDone());

            // when: 다음 상태 전이·조회 또는 재요청을 실행한다.
            jpaTransactionManager.commit(transaction);
        } finally {
            if (!transaction.isCompleted()) jpaTransactionManager.rollback(transaction);
        }

        // then: 결과와 DB 상태를 검증한다.
        assertEquals(first.hold(), pending.get(5, TimeUnit.SECONDS).hold());
        assertEquals(1, count("seat_hold"));
    }

    /** 같은 키의 첫 트랜잭션이 롤백되면 대기 요청이 현재 좌석을 다시 판단해 생성한다. */
    @Test
    @DisplayName("같은 키의 첫 트랜잭션이 롤백되면 대기 요청이 현재 좌석을 다시 판단해 생성한다")
    void pendingKeyCanContinueAfterRollback() throws Exception {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.
        var transaction = jpaTransactionManager.getTransaction(new DefaultTransactionDefinition());
        Future<HoldResult> pending;
        long rolledBackId;
        try {
            rolledBackId = create("user", "key", a).hold().holdId();
            int blocker = jdbcTemplate.queryForObject("SELECT pg_backend_pid()", Integer.class);

            // when: 같은 키의 대기 요청을 시작하고 첫 트랜잭션을 롤백한다.
            pending = workers.submit(() -> create("user", "key", a));
            awaitBlockedBy(blocker);
        } finally {
            jpaTransactionManager.rollback(transaction);
        }

        // then: 결과와 DB 상태를 검증한다.
        assertNotEquals(rolledBackId, pending.get(5, TimeUnit.SECONDS).hold().holdId());
        assertEquals(1, count("seat_hold"));
        assertEquals(1, count("hold_request"));
    }

    /** 좌석 잠금 대기 초과는 503이며 키를 거절로 고정하지 않아 잠금 해제 후 같은 키로 성공할 수 있다. */
    @Test
    @DisplayName("좌석 잠금 대기 초과는 503이며 키를 거절로 고정하지 않아 잠금 해제 후 같은 키로 성공할 수 있다")
    void seatLockTimeoutIsRetryableAndDoesNotBlockOtherSeats() throws Exception {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.
        try (var blocker = lockedSeat(a)) {

            // when & then: 잠긴 좌석을 요청하고 대기 초과 응답을 확인한다.
            mockMvc.perform(postHold("user", "busy", List.of(a))).andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("TEMPORARY_FAILURE"));

            // then: 결과와 DB 상태를 검증한다.
            assertEquals(0, count("hold_request"));
            assertNotNull(create("other", "free", b).hold());
            blocker.rollback();
        }
        assertNotNull(create("user", "busy", a).hold());
        assertEquals(2, count("seat_hold"));
    }

    /** 좌석 잠금 후에 판단 시각을 읽어 만료 경계를 판정하고 새 선점의 만료 시각을 계산한다. */
    @Test
    @DisplayName("좌석 잠금 후에 판단 시각을 읽어 만료 경계를 판정하고 새 선점의 만료 시각을 계산한다")
    void decisionTimeIsReadAfterLockAcquisition() throws Exception {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.
        Instant decision = Instant.parse("2030-01-01T00:00:00.123456Z");
        long old = create("old", "old", a).hold().holdId();
        jdbcTemplate.update("UPDATE seat_hold SET created_at = ?, expires_at = ? WHERE id = ?",
                offset(decision.minusSeconds(300)), offset(decision), old);
        doReturn(decision.minusNanos(1000)).when(databaseOperations).now();
        Future<HoldResult> pending;
        try (var blocker = lockedSeat(a)) {
            int pid;
            try (var statement = blocker.createStatement(); var result = statement.executeQuery("SELECT pg_backend_pid()")) {
                assertTrue(result.next()); pid = result.getInt(1);
            }

            // when: 잠금 대기 중 만료 경계를 지나게 한 뒤 잠금을 해제한다.
            pending = workers.submit(() -> create("new", "new", a));
            awaitBlockedBy(pid);
            doReturn(decision).when(databaseOperations).now();
            blocker.rollback();
        }
        var hold = pending.get(5, TimeUnit.SECONDS).hold();

        // then: 결과와 DB 상태를 검증한다.
        assertNotNull(hold);
        assertEquals(decision.plusSeconds(300), hold.expiresAt());
        assertEquals(decision, time("created_at", hold.holdId()));
    }

    /** 정확히 만료된 좌석은 이전 선점이 잠겨 있어도 재선점하고 과거 상태와 좌석 관계를 보존한다. */
    @Test
    @DisplayName("정확히 만료된 좌석은 이전 선점이 잠겨 있어도 재선점하고 과거 상태와 좌석 관계를 보존한다")
    void expiredOwnerIsReadWithoutReverseLockOrCleanup() throws Exception {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.
        long old = create("old", "old", a).hold().holdId();
        Instant decision = Instant.parse("2030-01-01T00:00:00Z");
        jdbcTemplate.update("UPDATE seat_hold SET created_at = ?, expires_at = ? WHERE id = ?",
                offset(decision.minusSeconds(300)), offset(decision), old);
        doReturn(decision).when(databaseOperations).now();
        try (var blocker = dataSource.getConnection()) {
            blocker.setAutoCommit(false);
            try (var statement = blocker.prepareStatement("SELECT id FROM seat_hold WHERE id = ? FOR UPDATE")) {
                statement.setLong(1, old); statement.executeQuery().close();
            }

            // when: 이전 선점이 잠긴 상태에서 만료된 좌석을 다시 선점한다.
            var hold = create("new", "new", a).hold();

            // then: 결과와 DB 상태를 검증한다.
            assertNotNull(hold);
            assertEquals(hold.holdId(), number("SELECT current_hold_id FROM performance_seat WHERE id = ?", a));
            assertEquals("HELD", jdbcTemplate.queryForObject("SELECT status FROM seat_hold WHERE id = ?", String.class, old));
            assertEquals(2, count("hold_seat"));
            blocker.rollback();
        }
    }

    /** 두 번째 좌석 저장에서 기술 오류가 나면 첫 좌석·선점·요청 기록까지 롤백하고 같은 키를 재시도할 수 있다. */
    @Test
    @DisplayName("두 번째 좌석 저장에서 기술 오류가 나면 첫 좌석·선점·요청 기록까지 롤백하고 같은 키를 재시도할 수 있다")
    void failureMidWriteRollsBackEntireHold() throws Exception {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.
        jdbcTemplate.execute("ALTER TABLE hold_seat ADD CONSTRAINT injected_failure CHECK (performance_seat_id <> " + b + ")");
        try {

            // when & then: 두 번째 좌석 저장에 실패하는 요청의 오류 응답을 확인한다.
            mockMvc.perform(postHold("user", "key", List.of(a, b))).andExpect(status().isInternalServerError());

            // then: 결과와 DB 상태를 검증한다.
            assertEquals(0, count("seat_hold"));
            assertEquals(0, count("hold_seat"));
            assertEquals(0, count("hold_request"));
            assertEquals("AVAILABLE", seatState(a));
            assertEquals("AVAILABLE", seatState(b));
        } finally {
            jdbcTemplate.execute("ALTER TABLE hold_seat DROP CONSTRAINT injected_failure");
        }
        assertNotNull(create("user", "key", a, b).hold());
    }

    /** 메서드 본문이 끝난 후 커밋 단계에서 실패해도 성공 응답 없이 전체 변경을 롤백한다. */
    @Test
    @DisplayName("서비스 반환 후 커밋 제약 위반도 500을 반환하고 요청·선점·좌석 변경을 모두 롤백한다")
    void commitFailureRollsBackAndReturnsError() throws Exception {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.
        jdbcTemplate.execute("CREATE TABLE commit_failure_target(id BIGINT PRIMARY KEY)");
        jdbcTemplate.execute("ALTER TABLE hold_request ADD CONSTRAINT injected_commit_failure "
                + "FOREIGN KEY (hold_id) REFERENCES commit_failure_target(id) DEFERRABLE INITIALLY DEFERRED");
        try {

            // when & then: 커밋 제약 위반을 일으키는 선점 요청을 전송한다.
            mockMvc.perform(postHold("user", "key", List.of(a, b)))
                    .andExpect(status().isInternalServerError())
                    .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));

            // then: 결과와 DB 상태를 검증한다.
            assertEquals(0, count("seat_hold"));
            assertEquals(0, count("hold_seat"));
            assertEquals(0, count("hold_request"));
            assertEquals("AVAILABLE", seatState(a));
            assertEquals("AVAILABLE", seatState(b));
        } finally {
            jdbcTemplate.execute("ALTER TABLE hold_request DROP CONSTRAINT injected_commit_failure");
            jdbcTemplate.execute("DROP TABLE commit_failure_target");
        }
        assertNotNull(create("user", "key", a, b).hold());
    }

    /** 만료된 좌석의 소유 관계가 잘못됐으면 빈 좌석으로 추측하지 않고 롤백한다. */
    @Test
    @DisplayName("만료된 좌석의 소유 관계가 잘못됐으면 빈 좌석으로 추측하지 않고 롤백한다")
    void brokenOwnershipIsNotAvailable() {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.
        create("owner", "original", a);
        jdbcTemplate.update("UPDATE seat_hold SET created_at = now() - interval '2 days', expires_at = now() - interval '1 day'");
        jdbcTemplate.update("DELETE FROM hold_seat");

        // when & then: 소유 관계가 깨진 좌석의 선점 요청에서 예외를 확인한다.
        var failure = assertThrows(ApiException.class, () -> create("new", "new", a));

        // then: 결과와 DB 상태를 검증한다.
        assertEquals(ErrorCode.INTERNAL_ERROR, failure.code());
        assertEquals(1, count("hold_request"));
        assertEquals(1, count("seat_hold"));
        assertEquals("HELD", seatState(a));
    }

    /** JDBC로 넣은 모든 생명주기 시각·JSON과 복합 키·외래키를 JPA로 정확히 복원한다. */
    @Test
    @DisplayName("도메인별 엔티티가 테이블의 전체 컬럼과 복합 키·외래키 관계를 복원한다")
    void entitiesMapFullRowsAndRelationships() {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.
        HoldResponse first = create("owner", "success", a).hold();
        assertEquals(ErrorCode.SEAT_UNAVAILABLE, create("other", "rejected", a).error());
        Instant confirmed = Instant.parse("2026-10-03T01:02:03.123456Z");
        Instant cancelled = confirmed.plusSeconds(1);
        jdbcTemplate.update("UPDATE seat_hold SET confirmed_at = ?, user_cancelled_at = ?, updated_at = ? WHERE id = ?",
                offset(confirmed), offset(cancelled), offset(cancelled), first.holdId());
        jdbcTemplate.update("UPDATE hold_request SET rejection_details = CAST(? AS json) WHERE idempotency_key = 'rejected'",
                "{\"seatIds\": [" + a + "]}");
        new TransactionTemplate(jpaTransactionManager).executeWithoutResult(transaction -> {

            // when: 저장된 선점을 JPA 엔티티로 조회한다.
            SeatHold hold = entityManager.find(SeatHold.class, first.holdId());

            // then: 결과와 DB 상태를 검증한다.
            assertEquals("owner", hold.getUserId());
            assertEquals(HoldStatus.HELD, hold.getStatus());
            assertEquals(first.expiresAt(), hold.getExpiresAt());
            assertEquals(first.expiresAt().minus(Duration.ofMinutes(5)), hold.getCreatedAt());
            assertEquals(confirmed, hold.getConfirmedAt());
            assertEquals(cancelled, hold.getUserCancelledAt());
            assertEquals(cancelled, hold.getUpdatedAt());

            // when: 다음 상태 전이·조회 또는 재요청을 실행한다.
            PerformanceSeat seat = entityManager.find(PerformanceSeat.class, a);

            // then: 결과와 DB 상태를 검증한다.
            assertEquals(performance, seat.getPerformance().getId());
            assertEquals("HOLD-01", seat.getPerformance().getName());
            assertEquals("A1", seat.getSeatNumber());
            assertEquals(SeatStatus.HELD, seat.getStatus());
            assertEquals(hold, seat.getCurrentHold());

            // when: 다음 상태 전이·조회 또는 재요청을 실행한다.
            HoldSeat relation = entityManager.find(HoldSeat.class, new HoldSeatId(first.holdId(), a));

            // then: 결과와 DB 상태를 검증한다.
            assertEquals(first.holdId(), relation.getId().getHoldId());
            assertEquals(a, relation.getId().getPerformanceSeatId());
            assertEquals(hold, relation.getHold());
            assertEquals(seat, relation.getPerformanceSeat());

            // when: 다음 상태 전이·조회 또는 재요청을 실행한다.
            HoldRequest success = entityManager.find(HoldRequest.class, new HoldRequestId("owner", "success"));

            // then: 결과와 DB 상태를 검증한다.
            assertEquals("owner", success.getId().getUserId());
            assertEquals("success", success.getId().getIdempotencyKey());
            assertEquals(RequestStatus.SUCCEEDED, success.getStatus());
            assertEquals(hold, success.getHold());
            assertEquals(List.of(a), objectMapper.readValue(success.getRequestPayload(), HoldRequestPayload.class).seatIds());
            assertNotNull(success.getCreatedAt());
            assertEquals(hold.getCreatedAt(), success.getCompletedAt());
            assertNull(success.getRejectionCode());
            assertNull(success.getRejectionDetails());

            // when: 다음 상태 전이·조회 또는 재요청을 실행한다.
            HoldRequest rejected = entityManager.find(HoldRequest.class, new HoldRequestId("other", "rejected"));

            // then: 결과와 DB 상태를 검증한다.
            assertEquals(RequestStatus.REJECTED, rejected.getStatus());
            assertNull(rejected.getHold());
            assertEquals(ErrorCode.SEAT_UNAVAILABLE, rejected.getRejectionCode());
            assertEquals(a, objectMapper.readTree(rejected.getRejectionDetails()).get("seatIds").get(0).asLong());
            assertNotNull(rejected.getCompletedAt());
        });
    }

    /** 응답 유실 후 새 서비스 인스턴스로 재전송해도 DB의 커밋 결과를 반환하고 새 선점을 만들지 않는다. */
    @Test
    @DisplayName("응답 유실 후 새 서비스 인스턴스로 재전송해도 DB의 커밋 결과를 반환하고 새 선점을 만들지 않는다")
    void replayFromAnotherInstanceUsesPersistedResult() {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.
        var first = create("user", "key", a).hold();
        var another = autowireCapableBeanFactory.createBean(HoldService.class);

        // when: 새 서비스 인스턴스로 같은 요청을 재전송한다.
        var replay = another.create("user", "key", new CreateHoldRequest(performance, List.of(a)));

        // then: 결과와 DB 상태를 검증한다.
        assertTrue(replay.replayed());
        assertEquals(first, replay.hold());
        assertEquals(1, count("seat_hold"));
    }

    /** 같은 키의 잠금 대기 초과는 최초 처리 내용을 바꾸지 않으며 커밋 후 재전송으로 결과를 확인한다. */
    @Test
    @DisplayName("같은 키의 잠금 대기 초과는 최초 처리 내용을 바꾸지 않으며 커밋 후 재전송으로 결과를 확인한다")
    void keyTimeoutKeepsOriginalOutcome() throws Exception {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.
        var transaction = jpaTransactionManager.getTransaction(new DefaultTransactionDefinition());
        HoldResult first;
        try {
            first = create("user", "key", a);

            // when & then: 같은 키로 요청하고 대기 초과 응답을 확인한다.
            var pending = workers.submit(() -> mockMvc.perform(postHold("user", "key", List.of(a)))
                    .andExpect(status().isServiceUnavailable()).andReturn());
            pending.get(6, TimeUnit.SECONDS);

            // then: 결과와 DB 상태를 검증한다.
            assertEquals(1, count("hold_request"));
            assertEquals("SUCCEEDED", jdbcTemplate.queryForObject("SELECT status FROM hold_request", String.class));

            // when: 다음 상태 전이·조회 또는 재요청을 실행한다.
            jpaTransactionManager.commit(transaction);
        } finally {
            if (!transaction.isCompleted()) jpaTransactionManager.rollback(transaction);
        }

        // when & then: 요청을 실행하고 결과를 확인한다.
        assertEquals(first.hold(), create("user", "key", a).hold());
        assertEquals(1, count("seat_hold"));
    }

    /** 만료 시각 1마이크로초 전에는 다른 사용자의 선점을 거절한다. */
    @Test
    @DisplayName("만료 시각 1마이크로초 전에는 다른 사용자의 선점을 거절한다")
    void oneMicrosecondBeforeExpiryIsNotAvailable() {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.
        var old = create("old", "old", a).hold();
        doReturn(old.expiresAt().minusNanos(1000)).when(databaseOperations).now();

        // when & then: 만료 직전 선점 요청의 거절 결과를 확인한다.
        assertEquals(ErrorCode.SEAT_UNAVAILABLE, create("new", "new", a).error());

        // then: 결과와 DB 상태를 검증한다.
        assertEquals(old.holdId(), number("SELECT current_hold_id FROM performance_seat WHERE id = ?", a));
    }

    /** 외부에서 잘못 커밋한 PROCESSING 기록은 성공으로 추측하거나 다시 실행하지 않는다. */
    @Test
    @DisplayName("외부에서 잘못 커밋한 PROCESSING 기록은 성공으로 추측하거나 다시 실행하지 않는다")
    void incompleteCommittedRecordIsNotReexecuted() throws Exception {
        // given: @BeforeEach의 공연·좌석을 사용하고 필요한 사전 조건을 설정한다.
        jdbcTemplate.update("""
                INSERT INTO hold_request(user_id, idempotency_key, request_payload, status, created_at)
                VALUES ('user', 'key', CAST(? AS json), 'PROCESSING', now())
                """, objectMapper.writeValueAsString(new HoldRequestPayload(performance, List.of(a))));

        // when & then: 미완료 기록의 같은 키로 요청하고 일시 오류 응답을 확인한다.
        mockMvc.perform(postHold("user", "key", List.of(a))).andExpect(status().isServiceUnavailable());

        // then: 결과와 DB 상태를 검증한다.
        assertEquals(0, count("seat_hold"));
        assertEquals("PROCESSING", jdbcTemplate.queryForObject("SELECT status FROM hold_request", String.class));
    }

    /** 주어진 사용자·키·좌석으로 실제 선점 서비스를 호출한다. */
    private HoldResult create(String user, String key, Long... seats) {
        return holdService.create(user, key, new CreateHoldRequest(performance, List.of(seats)));
    }

    /** 사용자 취소는 좌석 전체를 해제하고 최초 시각과 생성 요청 이력을 보존한다. */
    @Test
    @DisplayName("취소와 반복 취소는 204이며 최초 취소 시각과 선점 관계·요청 이력을 보존한다")
    void cancellationIsAtomicAndIdempotent() throws Exception {
        // given
        HoldResponse holdResponse = create("owner", "key", a, b).hold();
        // when
        mockMvc.perform(delete("/holds/{id}", holdResponse.holdId()).header("X-User-Id", "owner"))
                .andExpect(status().isNoContent());
        Instant instant = time("user_cancelled_at", holdResponse.holdId());
        Instant updatedAt = time("updated_at", holdResponse.holdId());
        mockMvc.perform(delete("/holds/{id}", holdResponse.holdId()).header("X-User-Id", "owner"))
                .andExpect(status().isNoContent());
        // then
        assertEquals("AVAILABLE", seatState(a));
        assertEquals("AVAILABLE", seatState(b));
        assertEquals(0, number("SELECT count(*) FROM performance_seat WHERE current_hold_id IS NOT NULL"));
        assertEquals(instant, time("user_cancelled_at", holdResponse.holdId()));
        assertEquals(updatedAt, time("updated_at", holdResponse.holdId()));
        assertEquals(HoldStatus.CANCELLED, create("owner", "key", a, b).hold().status());
        assertEquals(holdResponse.expiresAt(), time("expires_at", holdResponse.holdId()));
        assertEquals(2, count("hold_seat"));
        assertEquals(1, count("hold_request"));
    }

    /** 사용자 취소는 결제 제공자의 취소 완료를 의미하지 않는다. */
    @Test
    @DisplayName("대기 결제가 있는 선점을 취소해도 결제 상태는 PENDING을 유지한다")
    void cancellationLeavesPendingPaymentUntouched() {
        // given
        HoldResponse holdResponse = create("owner", "key", a).hold();
        jdbcTemplate.update("INSERT INTO payment(hold_id,status,created_at,updated_at) VALUES (?,'PENDING',now(),now())", holdResponse.holdId());
        // when
        holdCancellationService.cancel("owner", holdResponse.holdId());
        // then
        assertEquals("PENDING", jdbcTemplate.queryForObject("SELECT status FROM payment", String.class));
        assertEquals("AVAILABLE", seatState(a));
    }

    /** 소유자·존재·입력·확정 상태 검증의 거절은 기존 정보를 변경하지 않는다. */
    @Test
    @DisplayName("타인·없는 선점·잘못된 입력·판매 확정 선점의 취소를 거절한다")
    void invalidCancellationDoesNotMutate() throws Exception {
        // given
        HoldResponse holdResponse = create("owner", "key", a).hold();
        // when & then
        mockMvc.perform(delete("/holds/{id}", holdResponse.holdId()).header("X-User-Id", "other")).andExpect(status().isForbidden());
        mockMvc.perform(delete("/holds/{id}", Long.MAX_VALUE).header("X-User-Id", "owner")).andExpect(status().isNotFound());
        mockMvc.perform(delete("/holds/0").header("X-User-Id", "owner")).andExpect(status().isBadRequest());
        mockMvc.perform(delete("/holds/{id}", holdResponse.holdId())).andExpect(status().isBadRequest());
        mockMvc.perform(delete("/holds/{id}", holdResponse.holdId()).header("X-User-Id", " owner")).andExpect(status().isBadRequest());
        assertEquals("HELD", seatState(a));
        // given
        jdbcTemplate.update("UPDATE seat_hold SET status='CONFIRMED', confirmed_at=now()");
        jdbcTemplate.update("UPDATE performance_seat SET status='SOLD' WHERE id=?", a);
        // when & then
        mockMvc.perform(delete("/holds/{id}", holdResponse.holdId()).header("X-User-Id", "owner"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("HOLD_ALREADY_CONFIRMED"));
        assertEquals(0, number("SELECT count(*) FROM seat_hold WHERE user_cancelled_at IS NOT NULL"));
        assertEquals("SOLD", seatState(a));
    }

    /** 정확한 만료 경계의 취소는 만료와 취소 의도를 함께 남긴다. */
    @Test
    @DisplayName("정확한 만료 시각의 취소는 EXPIRED와 최초 취소 의도를 함께 보존한다")
    void cancellationAtExpiryKeepsExpiredStatus() {
        // given
        HoldResponse holdResponse = create("owner", "key", a).hold();
        doReturn(holdResponse.expiresAt()).when(databaseOperations).now();
        // when
        holdCancellationService.cancel("owner", holdResponse.holdId());
        // then
        assertEquals("EXPIRED", jdbcTemplate.queryForObject("SELECT status FROM seat_hold", String.class));
        assertEquals(holdResponse.expiresAt(), time("user_cancelled_at", holdResponse.holdId()));
        assertEquals("AVAILABLE", seatState(a));
    }





    /** 재선점된 좌석과 아직 이전 선점 소유인 좌석을 구분해 정리한다. */
    @Test
    @DisplayName("만료 후 사용자 취소는 다른 선점으로 넘어간 좌석을 해제하지 않는다")
    void cancelPreservesNewOwner() {
        // given
        HoldResponse oldHoldResponse = create("old", "key", a, b).hold();
        doReturn(oldHoldResponse.expiresAt()).when(databaseOperations).now();
        HoldResponse newHoldResponse = create("new", "key", a).hold();
        // when
        holdCancellationService.cancel("old", oldHoldResponse.holdId());
        // then
        assertEquals(newHoldResponse.holdId(), number("SELECT current_hold_id FROM performance_seat WHERE id=?", a));
        assertEquals("HELD", seatState(a));
        assertEquals("AVAILABLE", seatState(b));
        assertEquals(3, count("hold_seat"));
    }

    /** 취소와 신규 선점은 좌석 잠금 아래 전체 집합 단위로 경합한다. */
    @Test
    @DisplayName("취소와 역순 다중 좌석 재선점이 경합해도 부분 선점과 소유 유실이 없다")
    void cancellationRacesWithCreation() throws Exception {
        // given
        HoldResponse holdResponse = create("old", "key", a, b).hold();
        // when
        List<HoldResult> holdResults = race(2, index -> {
            if (index == 0) {
                holdCancellationService.cancel("old", holdResponse.holdId());
                return HoldResult.success(holdResponse, false);
            }
            return create("new", "key", b, a);
        });
        // then
        HoldResult holdResult = holdResults.get(1);
        if (holdResult.hold() != null) {
            assertEquals(2, number("SELECT count(*) FROM performance_seat WHERE current_hold_id=?", holdResult.hold().holdId()));
        } else {
            assertEquals(ErrorCode.SEAT_UNAVAILABLE, holdResult.error());
            assertEquals("AVAILABLE", seatState(a));
            assertEquals("AVAILABLE", seatState(b));
        }
        assertEquals(0, number("SELECT count(*) FROM performance_seat WHERE current_hold_id=?", holdResponse.holdId()));
    }



    /** 잠금 해제 후 읽은 시각으로 만료 여부를 판단한다. */
    @Test
    @DisplayName("취소는 좌석 잠금 대기 후 시각을 읽어 EXPIRED와 취소 의도를 저장한다")
    void cancellationReadsTimeAfterSeatLock() throws Exception {
        // given
        HoldResponse holdResponse = create("owner", "key", a).hold();
        doReturn(holdResponse.expiresAt().minusNanos(1000)).when(databaseOperations).now();
        Future<?> future;
        try (Connection connection = lockedSeat(a)) {
            int blocker;
            try (var statement = connection.createStatement(); var resultSet = statement.executeQuery("SELECT pg_backend_pid()")) {
                assertTrue(resultSet.next());
                blocker = resultSet.getInt(1);
            }
            // when
            future = workers.submit(() -> holdCancellationService.cancel("owner", holdResponse.holdId()));
            awaitBlockedBy(blocker);
            doReturn(holdResponse.expiresAt()).when(databaseOperations).now();
            connection.rollback();
        }
        future.get(5, TimeUnit.SECONDS);
        // then
        assertEquals("EXPIRED", jdbcTemplate.queryForObject("SELECT status FROM seat_hold", String.class));
        assertEquals(holdResponse.expiresAt(), time("user_cancelled_at", holdResponse.holdId()));
    }

    /** 한 좌석의 해제 실패가 취소 상태와 다른 좌석까지 롤백하는지 확인한다. */
    @Test
    @DisplayName("좌석 해제 실패는 취소와 전체 좌석 변경을 롤백하고 재시도할 수 있다")
    void releaseFailureRollsBackCancellation() {
        // given
        HoldResponse holdResponse = create("owner", "key", a, b).hold();
        jdbcTemplate.execute("ALTER TABLE performance_seat ADD CONSTRAINT release_failure CHECK (id <> " + b + " OR status <> 'AVAILABLE')");
        try {
            // when & then
            assertThrows(RuntimeException.class, () -> holdCancellationService.cancel("owner", holdResponse.holdId()));
            assertEquals("HELD", jdbcTemplate.queryForObject("SELECT status FROM seat_hold", String.class));
            assertEquals(0, number("SELECT count(*) FROM seat_hold WHERE user_cancelled_at IS NOT NULL"));
            assertEquals("HELD", seatState(a));
            assertEquals("HELD", seatState(b));
        } finally {
            jdbcTemplate.execute("ALTER TABLE performance_seat DROP CONSTRAINT release_failure");
        }
        // when
        holdCancellationService.cancel("owner", holdResponse.holdId());
        // then
        assertEquals("AVAILABLE", seatState(a));
        assertEquals("AVAILABLE", seatState(b));
    }

    /** 같은 선점의 동시 취소는 선점 행 잠금으로 직렬화한다. */
    @Test
    @DisplayName("같은 선점의 동시 취소는 모두 성공하고 최초 취소 시각과 좌석 해제를 보존한다")
    void concurrentCancellationsShareOneTransition() throws Exception {
        // given
        HoldResponse holdResponse = create("owner", "key", a, b).hold();
        Instant instant = holdResponse.expiresAt().minusNanos(1000);
        doReturn(instant).when(databaseOperations).now();
        // when
        race(6, index -> {
            holdCancellationService.cancel("owner", holdResponse.holdId());
            return HoldResult.success(holdResponse, false);
        });
        // then
        assertEquals("CANCELLED", jdbcTemplate.queryForObject("SELECT status FROM seat_hold", String.class));
        assertEquals(instant, time("user_cancelled_at", holdResponse.holdId()));
        assertEquals(instant, time("updated_at", holdResponse.holdId()));
        assertEquals("AVAILABLE", seatState(a));
        assertEquals("AVAILABLE", seatState(b));
        assertEquals(2, count("hold_seat"));
    }

    /** 잠금 시간 초과는 취소 의도를 남기지 않고 잠금 해제 후 재시도를 허용한다. */
    @Test
    @DisplayName("취소의 좌석 잠금 시간 초과는 503과 전체 롤백이며 재요청으로 취소할 수 있다")
    void cancellationLockTimeoutIsRetryable() throws Exception {
        // given
        HoldResponse holdResponse = create("owner", "key", a, b).hold();
        holdProperties.setLockWait(Duration.ofMillis(100));
        try (Connection connection = lockedSeat(b)) {
            // when & then
            mockMvc.perform(delete("/holds/{id}", holdResponse.holdId()).header("X-User-Id", "owner"))
                    .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("TEMPORARY_FAILURE"));
            assertEquals(0, number("SELECT count(*) FROM seat_hold WHERE user_cancelled_at IS NOT NULL"));
            assertEquals("HELD", seatState(a));
            assertEquals("HELD", seatState(b));
            connection.rollback();
        }
        // when
        holdCancellationService.cancel("owner", holdResponse.holdId());
        // then
        assertEquals("AVAILABLE", seatState(a));
        assertEquals("AVAILABLE", seatState(b));
    }

    /** 선점 행 잠금 대기 중 확정되면 잠금 획득 후 최신 상태를 기준으로 거절한다. */
    @Test
    @DisplayName("선점 행 잠금 대기 중 확정이 커밋되면 취소는 최신 CONFIRMED를 보고 거절한다")
    void cancellationSeesConfirmationCommittedWhileWaiting() throws Exception {
        // given: 결제 서비스 대신 별도 트랜잭션으로 확정 상태 전이를 재현한다.
        HoldResponse holdResponse = create("owner", "key", a).hold();
        Future<?> future;
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (var preparedStatement = connection.prepareStatement("UPDATE seat_hold SET status='CONFIRMED', confirmed_at=now() WHERE id=?")) {
                preparedStatement.setLong(1, holdResponse.holdId());
                preparedStatement.executeUpdate();
            }
            int blocker;
            try (var statement = connection.createStatement(); var resultSet = statement.executeQuery("SELECT pg_backend_pid()")) {
                assertTrue(resultSet.next());
                blocker = resultSet.getInt(1);
            }
            // when
            future = workers.submit(() -> mockMvc.perform(delete("/holds/{id}", holdResponse.holdId()).header("X-User-Id", "owner"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("HOLD_ALREADY_CONFIRMED")));
            awaitBlockedBy(blocker);
            try (var preparedStatement = connection.prepareStatement("UPDATE performance_seat SET status='SOLD' WHERE id=?")) {
                preparedStatement.setLong(1, a);
                preparedStatement.executeUpdate();
            }
            connection.commit();
        }
        future.get(5, TimeUnit.SECONDS);
        // then
        assertEquals("SOLD", seatState(a));
        assertEquals(0, number("SELECT count(*) FROM seat_hold WHERE user_cancelled_at IS NOT NULL"));
    }

    /** 선점 생성 HTTP 요청의 헤더와 JSON 본문을 구성한다. */
    private MockHttpServletRequestBuilder postHold(String user, String key, List<Long> seats) {
        return post("/holds").header("X-User-Id", user).header("Idempotency-Key", key)
                .contentType("application/json").content(objectMapper.writeValueAsString(new CreateHoldRequest(performance, seats)));
    }

    /** 모든 요청을 같은 출발 지점에서 동시에 시작하고 제한 시간 안에 결과를 수집한다. */
    private List<HoldResult> race(int count, java.util.function.IntFunction<HoldResult> action) throws Exception {
        var barrier = new CyclicBarrier(count);
        var futures = new ArrayList<Future<HoldResult>>();
        for (int index = 0; index < count; index++) {
            final int participant = index;
            futures.add(workers.submit(() -> { barrier.await(5, TimeUnit.SECONDS); return action.apply(participant); }));
        }
        var results = new ArrayList<HoldResult>();
        for (var future : futures) results.add(future.get(10, TimeUnit.SECONDS));
        return results;
    }

    /** 임의 시간 경과 대신 DB가 보고하는 실제 잠금 대기를 확인한다. */
    private void awaitBlockedBy(int blocker) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            boolean blocked = Boolean.TRUE.equals(jdbcTemplate.queryForObject("""
                    SELECT EXISTS(SELECT 1 FROM pg_stat_activity a
                    WHERE a.datname = current_database() AND ? = ANY(pg_blocking_pids(a.pid)))
                    """, Boolean.class, blocker));
            if (blocked) return;
            Thread.sleep(10);
        }
        fail("실제 PostgreSQL 잠금 대기 상태를 확인하지 못했습니다");
    }

    /** 별도 연결에서 좌석 잠금을 유지하여 커밋 대기나 시간 초과 상황을 만든다. */
    private Connection lockedSeat(long seat) throws Exception {
        Connection connection = dataSource.getConnection();
        connection.setAutoCommit(false);
        try (var statement = connection.prepareStatement("SELECT id FROM performance_seat WHERE id = ? FOR UPDATE")) {
            statement.setLong(1, seat); statement.executeQuery().close();
        }
        return connection;
    }

    /** 테스트 공연에 가용 좌석을 하나 생성하고 ID를 반환한다. */
    private long seat(long performanceId, String number) {
        return id("INSERT INTO performance_seat(performance_id, seat_number, status) VALUES (?, ?, 'AVAILABLE') RETURNING id", performanceId, number);
    }
    /** 테스트 SQL을 실행해 생성 ID 또는 숫자 결과를 읽는다. */
    private long id(String sql, Object... arguments) { return jdbcTemplate.queryForObject(sql, Long.class, arguments); }
    /** 검증용 집계 또는 숫자 조회 결과를 읽는다. */
    private long number(String sql, Object... arguments) { return id(sql, arguments); }
    /** 고유 테스트 스키마의 지정 테이블 행 수를 센다. */
    private long count(String table) { return number("SELECT count(*) FROM " + table); }
    /** 응답용 계산 상태가 아닌 DB에 실제 저장된 좌석 상태를 읽는다. */
    private String seatState(long seat) { return jdbcTemplate.queryForObject("SELECT status FROM performance_seat WHERE id = ?", String.class, seat); }
    /** 선점의 저장 시각을 Instant로 읽어 기한·정밀도를 검증한다. */
    private Instant time(String column, long hold) { return jdbcTemplate.queryForObject("SELECT " + column + " FROM seat_hold WHERE id = ?", OffsetDateTime.class, hold).toInstant(); }
    /** 경계 시각 테스트의 Instant를 JDBC용 UTC 시각으로 변환한다. */
    private OffsetDateTime offset(Instant time) { return time.atOffset(ZoneOffset.UTC); }
}
