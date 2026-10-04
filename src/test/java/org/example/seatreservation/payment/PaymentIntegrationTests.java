package org.example.seatreservation.payment;

import java.sql.Connection;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import javax.sql.DataSource;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.example.seatreservation.paymentevent.service.PaymentEventTransactionService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;
import org.example.seatreservation.common.exception.*;
import org.example.seatreservation.common.persistence.DatabaseOperations;
import org.example.seatreservation.hold.config.HoldProperties;
import org.example.seatreservation.hold.dto.*;
import org.example.seatreservation.hold.service.*;
import org.example.seatreservation.payment.config.PaymentProperties;
import org.example.seatreservation.payment.dto.PaymentResponse;
import org.example.seatreservation.payment.enums.PaymentStatus;
import org.example.seatreservation.payment.service.PaymentPreparationService;
import org.example.seatreservation.paymentevent.dto.*;
import org.example.seatreservation.paymentevent.enums.*;
import org.example.seatreservation.paymentevent.service.PaymentEventService;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 실제 PostgreSQL 고유 스키마에서 결제·이벤트·후속 조치와 동시성 및 전체 롤백을 검증한다. */
@SpringBootTest
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("PAY-01 실제 PostgreSQL 결제 이벤트와 정합성 검증")
class PaymentIntegrationTests {
    private static final String SCHEMA = "pay01_test_" + UUID.randomUUID().toString().replace("-", "");
    private static final String OCCURRED = "2026-10-03T03:00:00.123456Z";
    @Autowired DataSource dataSource;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper objectMapper;
    @Autowired HoldService holdService;
    @Autowired HoldCancellationService holdCancellationService;
    @Autowired HoldProperties holdProperties;
    @Autowired PaymentProperties paymentProperties;
    @Autowired PaymentPreparationService paymentPreparationService;
    @Autowired PaymentEventService paymentEventService;
    @Autowired PaymentEventTransactionService paymentEventTransactionService;
    @Autowired JpaTransactionManager jpaTransactionManager;
    @MockitoSpyBean DatabaseOperations databaseOperations;
    private long performanceId;
    private long a;
    private long b;
    private ExecutorService executorService;

    /** HTTP와 병렬 작업의 연결을 이번 테스트 전용 스키마로 한정한다. */
    @DynamicPropertySource
    static void isolatedConnections(DynamicPropertyRegistry dynamicPropertyRegistry) {
        dynamicPropertyRegistry.add("spring.datasource.hikari.connection-init-sql", () -> "SET search_path TO " + SCHEMA);
    }

    /** 업무 DB와 분리된 스키마에 기존 단일 DDL을 적용한다. */
    @BeforeAll
    void createSchema() throws Exception {
        try (Connection connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + SCHEMA);
            connection.setSchema(SCHEMA);
            new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).populate(connection);
        }
    }

    /** 이번 실행에서 생성한 스키마만 삭제한다. */
    @AfterAll
    void removeSchema() throws Exception {
        try (Connection connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA " + SCHEMA + " CASCADE");
        }
    }

    /** 테스트별 공연·좌석·설정과 병렬 실행기를 준비한다. */
    @BeforeEach
    void fixtures() {
        assertEquals(SCHEMA, jdbcTemplate.queryForObject("SELECT current_schema()", String.class));
        performanceId = number("INSERT INTO performance(name) VALUES ('PAY-01') RETURNING id");
        a = number("INSERT INTO performance_seat(performance_id,seat_number,status) VALUES (?,'A1','AVAILABLE') RETURNING id", performanceId);
        b = number("INSERT INTO performance_seat(performance_id,seat_number,status) VALUES (?,'A2','AVAILABLE') RETURNING id", performanceId);
        holdProperties.setHoldDuration(Duration.ofMinutes(5));
        holdProperties.setLockWait(Duration.ofSeconds(3));
        paymentProperties.setLateApprovalWindow(Duration.ofMinutes(5));
        executorService = Executors.newFixedThreadPool(6);
    }

    /** 병렬 작업 종료 후 테스트 데이터와 시계 모의 동작을 정리한다. */
    @AfterEach
    void cleanFixtures() throws Exception {
        executorService.shutdownNow();
        assertTrue(executorService.awaitTermination(10, TimeUnit.SECONDS));
        reset(databaseOperations);
        assertEquals(SCHEMA, jdbcTemplate.queryForObject("SELECT current_schema()", String.class));
        jdbcTemplate.execute("TRUNCATE performance,seat_hold,hold_request,performance_seat,hold_seat,payment,payment_event,payment_follow_up");
    }

    /** 준비 API의 동시 재요청은 유효한 선점에 결제를 하나만 만든다. */
    @Test
    @DisplayName("동시 결제 준비는 하나의 PENDING 결제와 고정된 선점 기한을 반환한다")
    void concurrentPreparationCreatesOnePayment() throws Exception {
        // given
        HoldResponse holdResponse = hold("owner", a, b);
        // when
        List<PaymentResponse> paymentResponses = race(6, index -> paymentPreparationService.prepare("owner", holdResponse.holdId()));
        // then
        assertEquals(1, paymentResponses.stream().map(PaymentResponse::paymentId).distinct().count());
        assertTrue(paymentResponses.stream().allMatch(paymentResponse -> paymentResponse.status() == PaymentStatus.PENDING));
        assertEquals(1, count("payment"));
        assertEquals(holdResponse.expiresAt(), time("seat_hold", "expires_at", holdResponse.holdId()));
        mockMvc.perform(post("/holds/{id}/payment", holdResponse.holdId()).header("X-User-Id", "owner"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.paymentId").value(paymentResponses.get(0).paymentId()));
    }

    /** 부적절한 준비 요청은 결제 행을 생성하지 않는다. */
    @Test
    @DisplayName("타인·부재·잘못된 입력·만료·취소 선점의 신규 결제 준비를 거절한다")
    void invalidPreparationIsNotPersisted() throws Exception {
        // given
        HoldResponse holdResponse = hold("owner", a);
        // when & then
        mockMvc.perform(post("/holds/{id}/payment", holdResponse.holdId()).header("X-User-Id", "other")).andExpect(status().isForbidden());
        mockMvc.perform(post("/holds/{id}/payment", Long.MAX_VALUE).header("X-User-Id", "owner")).andExpect(status().isNotFound());
        mockMvc.perform(post("/holds/0/payment").header("X-User-Id", "owner")).andExpect(status().isBadRequest());
        mockMvc.perform(post("/holds/{id}/payment", holdResponse.holdId())).andExpect(status().isBadRequest());
        doReturn(holdResponse.expiresAt()).when(databaseOperations).now();
        assertEquals(ErrorCode.HOLD_NOT_PAYABLE, assertThrows(ApiException.class,
                () -> paymentPreparationService.prepare("owner", holdResponse.holdId())).code());
        reset(databaseOperations);
        holdCancellationService.cancel("owner", holdResponse.holdId());
        assertEquals(ErrorCode.HOLD_NOT_PAYABLE, assertThrows(ApiException.class,
                () -> paymentPreparationService.prepare("owner", holdResponse.holdId())).code());
        assertEquals(0, count("payment"));
    }

    /** 정상 승인·동일 이벤트·다른 ID 반복 승인·제공자 취소의 전체 흐름을 검증한다. */
    @Test
    @DisplayName("정상 승인은 전체 좌석을 SOLD로 확정하고 중복은 이력을 보존하며 제공자 취소는 해제한다")
    void normalApprovalReplayAndCancellation() throws Exception {
        // given
        HoldResponse holdResponse = hold("owner", a, b);
        PaymentResponse paymentResponse = prepare(holdResponse, "owner");
        // when
        PaymentEventResponse paymentEventResponse = event("approved", paymentResponse, PaymentEventType.APPROVED);
        // then
        assertEquals(ProcessingResult.HOLD_CONFIRMED, paymentEventResponse.processingResult());
        assertNull(paymentEventResponse.reasonCode());
        assertEquals(2, number("SELECT count(*) FROM performance_seat WHERE status='SOLD'"));
        Instant confirmedAt = time("seat_hold", "confirmed_at", holdResponse.holdId());
        Instant updatedAt = time("payment", "updated_at", paymentResponse.paymentId());
        assertEquals(paymentEventResponse, event("approved", paymentResponse, PaymentEventType.APPROVED));
        assertEquals(ReasonCode.ALREADY_APPROVED, event("again", paymentResponse, PaymentEventType.APPROVED).reasonCode());
        assertEquals(updatedAt, time("payment", "updated_at", paymentResponse.paymentId()));
        assertEquals(PaymentStatus.APPROVED, prepare(holdResponse, "owner").status());
        assertEquals(0, count("payment_follow_up"));
        // when
        mockMvc.perform(post("/payments/events").contentType("application/json")
                .content(objectMapper.writeValueAsString(request("cancel", paymentResponse, PaymentEventType.CANCELLED))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.processingResult").value("PAYMENT_CANCELLED"));
        // then
        assertEquals(2, number("SELECT count(*) FROM performance_seat WHERE status='AVAILABLE' AND current_hold_id IS NULL"));
        assertEquals(confirmedAt, time("seat_hold", "confirmed_at", holdResponse.holdId()));
        assertEquals(0, number("SELECT count(*) FROM seat_hold WHERE user_cancelled_at IS NOT NULL"));
        assertEquals(PaymentStatus.CANCELLED, prepare(holdResponse, "owner").status());
        assertEquals(paymentEventResponse, event("approved", paymentResponse, PaymentEventType.APPROVED));
        assertEquals(3, count("payment_event"));
    }

    /** 취소 완료보다 늦게 전달된 승인은 결제를 되살리지 않는다. */
    @Test
    @DisplayName("취소가 승인보다 먼저 도착하면 늦은 승인과 반복 취소는 NO_CHANGE이며 환불을 추가하지 않는다")
    void cancellationBeforeApprovalWins() {
        // given
        HoldResponse holdResponse = hold("owner", a, b);
        PaymentResponse paymentResponse = prepare(holdResponse, "owner");
        // when
        event("cancel", paymentResponse, PaymentEventType.CANCELLED);
        Instant updatedAt = time("payment", "updated_at", paymentResponse.paymentId());
        // then
        assertEquals(ReasonCode.ALREADY_CANCELLED, event("late", paymentResponse, PaymentEventType.APPROVED).reasonCode());
        assertEquals(ReasonCode.ALREADY_CANCELLED, event("cancel-again", paymentResponse, PaymentEventType.CANCELLED).reasonCode());
        assertEquals(updatedAt, time("payment", "updated_at", paymentResponse.paymentId()));
        assertEquals(0, count("payment_follow_up"));
        assertEquals(2, number("SELECT count(*) FROM performance_seat WHERE status='AVAILABLE'"));
        assertEquals("CANCELLED", text("SELECT status FROM seat_hold"));
    }

    /** 사용자 취소 후 승인은 환불 필요이며 제공자 취소로만 완료된다. */
    @Test
    @DisplayName("사용자 취소 후 승인은 REQUIRED 한 건을 만들고 제공자 취소는 최초 원인을 유지하며 COMPLETED로 바꾼다")
    void userCancellationRequiresFollowUpThenCompletes() {
        // given
        HoldResponse holdResponse = hold("owner", a, b);
        PaymentResponse paymentResponse = prepare(holdResponse, "owner");
        holdCancellationService.cancel("owner", holdResponse.holdId());
        Instant userCancelledAt = time("seat_hold", "user_cancelled_at", holdResponse.holdId());
        // when
        PaymentEventResponse paymentEventResponse = event("approved", paymentResponse, PaymentEventType.APPROVED);
        // then
        assertEquals(ProcessingResult.FOLLOW_UP_REQUIRED, paymentEventResponse.processingResult());
        assertEquals(ReasonCode.USER_CANCELLED, paymentEventResponse.reasonCode());
        assertEquals("REQUIRED", text("SELECT status FROM payment_follow_up"));
        assertEquals(ReasonCode.ALREADY_APPROVED, event("repeat", paymentResponse, PaymentEventType.APPROVED).reasonCode());
        assertEquals(1, count("payment_follow_up"));
        // when
        event("cancel", paymentResponse, PaymentEventType.CANCELLED);
        // then
        assertEquals("COMPLETED", text("SELECT status FROM payment_follow_up"));
        assertEquals("approved", text("SELECT source_event_id FROM payment_follow_up"));
        assertEquals("USER_CANCELLED", text("SELECT reason_code FROM payment_follow_up"));
        assertEquals(1, number("SELECT count(*) FROM payment_follow_up WHERE completed_at IS NOT NULL AND requested_at IS NULL"));
        assertEquals(userCancelledAt, time("seat_hold", "user_cancelled_at", holdResponse.holdId()));
        assertEquals(paymentEventResponse, event("approved", paymentResponse, PaymentEventType.APPROVED));
    }

    /** 만료 경계와 예외 확정 상한 경계를 구분한다. */
    @Test
    @DisplayName("정확한 만료 시각부터 지연 확정을 허용하되 5분 상한에서는 환불 필요로 처리한다")
    void lateApprovalBoundaries() {
        // given
        HoldResponse firstHoldResponse = hold("one", a);
        HoldResponse secondHoldResponse = hold("two", b);
        PaymentResponse firstPaymentResponse = prepare(firstHoldResponse, "one");
        PaymentResponse secondPaymentResponse = prepare(secondHoldResponse, "two");
        // when
        doReturn(firstHoldResponse.expiresAt()).when(databaseOperations).now();
        PaymentEventResponse firstPaymentEventResponse = event("boundary", firstPaymentResponse, PaymentEventType.APPROVED);
        doReturn(secondHoldResponse.expiresAt().plusSeconds(300)).when(databaseOperations).now();
        PaymentEventResponse secondPaymentEventResponse = event("limit", secondPaymentResponse, PaymentEventType.APPROVED);
        // then
        assertEquals(ReasonCode.LATE_CONFIRMATION, firstPaymentEventResponse.reasonCode());
        assertEquals(ReasonCode.LATE_APPROVAL_WINDOW_EXCEEDED, secondPaymentEventResponse.reasonCode());
        assertEquals("SOLD", text("SELECT status FROM performance_seat WHERE id=?", a));
        assertEquals("AVAILABLE", text("SELECT status FROM performance_seat WHERE id=?", b));
        assertEquals("EXPIRED", text("SELECT status FROM seat_hold WHERE id=?", secondHoldResponse.holdId()));
        assertEquals(1, count("payment_follow_up"));
    }

    /** 변경된 예외 확정 상한 직전은 허용하고 경계는 거절한다. */
    @Test
    @DisplayName("설정한 지연 승인 상한의 1마이크로초 전까지 허용하고 상한은 독점 기간을 연장하지 않는다")
    void configurableWindowAndLastMicrosecond() {
        // given
        HoldResponse holdResponse = hold("owner", a);
        PaymentResponse paymentResponse = prepare(holdResponse, "owner");
        paymentProperties.setLateApprovalWindow(Duration.ofSeconds(60));
        // when
        doReturn(holdResponse.expiresAt().plusSeconds(60).minusNanos(1000)).when(databaseOperations).now();
        PaymentEventResponse paymentEventResponse = event("last", paymentResponse, PaymentEventType.APPROVED);
        // then
        assertEquals(ReasonCode.LATE_CONFIRMATION, paymentEventResponse.reasonCode());
        assertEquals(holdResponse.expiresAt(), time("seat_hold", "expires_at", holdResponse.holdId()));
    }

    /** 새 소유가 일부 좌석에 생기면 이전 선점 전체를 확정하지 않는다. */
    @Test
    @DisplayName("만료 후 일부 좌석이 재선점되면 부분 판매 없이 환불 필요를 저장하고 새 소유를 보존한다")
    void occupiedSeatRejectsWholeApproval() {
        // given
        HoldResponse oldHoldResponse = hold("old", a, b);
        PaymentResponse paymentResponse = prepare(oldHoldResponse, "old");
        doReturn(oldHoldResponse.expiresAt()).when(databaseOperations).now();
        HoldResponse newHoldResponse = hold("new", b);
        // when
        PaymentEventResponse paymentEventResponse = event("approved", paymentResponse, PaymentEventType.APPROVED);
        // then
        assertEquals(ReasonCode.SEAT_UNAVAILABLE, paymentEventResponse.reasonCode());
        assertEquals(0, number("SELECT count(*) FROM performance_seat WHERE status='SOLD'"));
        assertEquals("AVAILABLE", text("SELECT status FROM performance_seat WHERE id=?", a));
        assertEquals(newHoldResponse.holdId(), number("SELECT current_hold_id FROM performance_seat WHERE id=?", b));
        // when: 뒤에 좌석이 비어도 기존 환불 판정을 되돌리지 않는다.
        holdCancellationService.cancel("new", newHoldResponse.holdId());
        // then
        assertEquals(ReasonCode.ALREADY_APPROVED, event("repeat", paymentResponse, PaymentEventType.APPROVED).reasonCode());
        assertEquals(1, count("payment_follow_up"));
    }

    /** 만료 정리 여부와 관계없이 전체 좌석이 가용하면 예외 확정한다. */
    @Test
    @DisplayName("이미 EXPIRED로 정리된 선점도 사용자 취소 의도가 없고 좌석이 가용하면 지연 확정한다")
    void previouslyExpiredHoldCanConfirm() {
        // given: 보류된 정리 작업 대신 저장 상태만 픽스처로 재현한다.
        HoldResponse holdResponse = hold("owner", a, b);
        PaymentResponse paymentResponse = prepare(holdResponse, "owner");
        jdbcTemplate.update("UPDATE seat_hold SET status='EXPIRED'");
        jdbcTemplate.update("UPDATE performance_seat SET status='AVAILABLE',current_hold_id=NULL");
        doReturn(holdResponse.expiresAt()).when(databaseOperations).now();
        // when
        PaymentEventResponse paymentEventResponse = event("late", paymentResponse, PaymentEventType.APPROVED);
        // then
        assertEquals(ReasonCode.LATE_CONFIRMATION, paymentEventResponse.reasonCode());
        assertEquals(2, number("SELECT count(*) FROM performance_seat WHERE status='SOLD'"));
    }

    /** 연결 검증 오류는 이벤트 ID를 점유하지 않아 수정 후 처리할 수 있다. */
    @Test
    @DisplayName("미등록 결제와 연결 불일치는 이벤트를 저장하지 않고 같은 ID의 수정된 요청을 허용한다")
    void invalidConnectionsDoNotClaimEventId() throws Exception {
        // given
        HoldResponse holdResponse = hold("owner", a);
        PaymentResponse paymentResponse = prepare(holdResponse, "owner");
        // when & then
        postEvent(new PaymentEventRequest("event", Long.MAX_VALUE, holdResponse.holdId(), PaymentEventType.APPROVED, OCCURRED), 404, "PAYMENT_NOT_FOUND");
        postEvent(new PaymentEventRequest("event", paymentResponse.paymentId(), Long.MAX_VALUE, PaymentEventType.APPROVED, OCCURRED), 409, "PAYMENT_HOLD_MISMATCH");
        assertEquals(0, count("payment_event"));
        assertEquals("PENDING", text("SELECT status FROM payment"));
        assertEquals(ProcessingResult.HOLD_CONFIRMED, event("event", paymentResponse, PaymentEventType.APPROVED).processingResult());
    }

    /** 동일 시각의 다른 오프셋 표기는 같은 이벤트이며 실제 내용 변경은 충돌이다. */
    @Test
    @DisplayName("이벤트 시각은 실제 시각으로 비교하고 같은 ID의 결제·선점·종류·시각 변경을 거절한다")
    void eventSemanticEqualityAndConflict() throws Exception {
        // given
        HoldResponse holdResponse = hold("owner", a);
        PaymentResponse paymentResponse = prepare(holdResponse, "owner");
        PaymentEventResponse paymentEventResponse = event("event", paymentResponse, PaymentEventType.APPROVED);
        // when & then
        assertEquals(paymentEventResponse, paymentEventService.receive(new PaymentEventRequest("event", paymentResponse.paymentId(), holdResponse.holdId(),
                PaymentEventType.APPROVED, "2026-10-03T12:00:00.123456+09:00")));
        for (PaymentEventRequest paymentEventRequest : List.of(
                new PaymentEventRequest("event", Long.MAX_VALUE, holdResponse.holdId(), PaymentEventType.APPROVED, OCCURRED),
                new PaymentEventRequest("event", paymentResponse.paymentId(), Long.MAX_VALUE, PaymentEventType.APPROVED, OCCURRED),
                request("event", paymentResponse, PaymentEventType.CANCELLED),
                new PaymentEventRequest("event", paymentResponse.paymentId(), holdResponse.holdId(), PaymentEventType.APPROVED, "2026-10-03T03:00:00.123457Z"))) {
            postEvent(paymentEventRequest, 409, "EVENT_ID_CONFLICT");
        }
        assertEquals(1, count("payment_event"));
        assertEquals("APPROVED", text("SELECT status FROM payment"));
    }

    /** 형식·정밀도 오류를 반올림하거나 저장하지 않는다. */
    @Test
    @DisplayName("오프셋 없는 시각·7자리 소수·잘못된 날짜·ID·종류는 400이며 이벤트를 저장하지 않는다")
    void invalidEventInputsAreNotPersisted() throws Exception {
        // given
        PaymentResponse paymentResponse = prepare(hold("owner", a), "owner");
        // when & then
        for (String occurredAt : List.of("2026-10-03T03:00:00", "2026-10-03T03:00:00.1234567Z", "2026-02-30T03:00:00Z", "2026-10-03", "")) {
            postEvent(new PaymentEventRequest("event", paymentResponse.paymentId(), paymentResponse.holdId(), PaymentEventType.APPROVED, occurredAt), 400, "INVALID_REQUEST");
        }
        postEvent(new PaymentEventRequest(" ", paymentResponse.paymentId(), paymentResponse.holdId(), PaymentEventType.APPROVED, OCCURRED), 400, "INVALID_REQUEST");
        postEvent(new PaymentEventRequest("event", 0L, paymentResponse.holdId(), PaymentEventType.APPROVED, OCCURRED), 400, "INVALID_REQUEST");
        mockMvc.perform(post("/payments/events").contentType("application/json").content("{\"status\":\"PENDING\"}"))
                .andExpect(status().isBadRequest());
        assertEquals(0, count("payment_event"));
        assertEquals("PENDING", text("SELECT status FROM payment"));
    }

    /** 같은 이벤트의 동시 처리는 결과를 하나만 커밋한다. */
    @Test
    @DisplayName("동일 이벤트 동시 6회는 하나의 기록과 동일 확정 결과를 반환한다")
    void concurrentIdenticalEvents() throws Exception {
        // given
        PaymentResponse paymentResponse = prepare(hold("owner", a, b), "owner");
        // when
        List<PaymentEventResponse> paymentEventResponses = race(6, index -> event("same", paymentResponse, PaymentEventType.APPROVED));
        // then
        assertEquals(1, paymentEventResponses.stream().distinct().count());
        assertEquals(1, count("payment_event"));
        assertEquals(2, number("SELECT count(*) FROM performance_seat WHERE status='SOLD'"));
    }

    /** 다른 이벤트 ID로 재전송돼도 환불 필요는 하나만 생성한다. */
    @Test
    @DisplayName("서로 다른 승인 이벤트가 동시에 와도 최초 환불 필요와 원인 이벤트는 하나다")
    void concurrentApprovalsCreateOneFollowUp() throws Exception {
        // given
        HoldResponse holdResponse = hold("owner", a);
        PaymentResponse paymentResponse = prepare(holdResponse, "owner");
        holdCancellationService.cancel("owner", holdResponse.holdId());
        // when
        List<PaymentEventResponse> paymentEventResponses = race(6, index -> event("event-" + index, paymentResponse, PaymentEventType.APPROVED));
        // then
        assertEquals(1, paymentEventResponses.stream().filter(paymentEventResponse -> paymentEventResponse.processingResult() == ProcessingResult.FOLLOW_UP_REQUIRED).count());
        assertEquals(5, paymentEventResponses.stream().filter(paymentEventResponse -> paymentEventResponse.processingResult() == ProcessingResult.NO_CHANGE).count());
        assertEquals(6, count("payment_event"));
        assertEquals(1, count("payment_follow_up"));
    }

    /** 같은 ID가 서로 다른 결제에 동시에 쓰이면 패자의 업무 변경은 모두 롤백한다. */
    @Test
    @DisplayName("서로 다른 결제의 같은 이벤트 ID 삽입 충돌은 한 건만 커밋하고 패자의 판매·승인을 롤백한다")
    void crossPaymentEventCollisionRollsBackLoser() throws Exception {
        // given
        PaymentResponse firstPaymentResponse = prepare(hold("one", a), "one");
        PaymentResponse secondPaymentResponse = prepare(hold("two", b), "two");
        CyclicBarrier cyclicBarrier = new CyclicBarrier(2);
        ThreadLocal<AtomicInteger> calls = ThreadLocal.withInitial(AtomicInteger::new);
        doAnswer(invocation -> {
            if (calls.get().incrementAndGet() == 3) cyclicBarrier.await(5, TimeUnit.SECONDS);
            return invocation.callRealMethod();
        }).when(databaseOperations).now();
        // when
        List<Object> results = race(2, index -> {
            try { return event("collision", index == 0 ? firstPaymentResponse : secondPaymentResponse, PaymentEventType.APPROVED); }
            catch (ApiException apiException) { return apiException.code(); }
        });
        // then
        assertEquals(1, results.stream().filter(result -> result == ErrorCode.EVENT_ID_CONFLICT).count());
        assertEquals(1, count("payment_event"));
        assertEquals(1, number("SELECT count(*) FROM payment WHERE status='APPROVED'"));
        assertEquals(1, number("SELECT count(*) FROM payment WHERE status='PENDING'"));
        assertEquals(1, number("SELECT count(*) FROM performance_seat WHERE status='SOLD'"));
        assertEquals(1, number("SELECT count(*) FROM performance_seat WHERE status='HELD'"));
    }

    /** 승인과 제공자 취소의 도착 순서가 달라도 최종 취소 상태는 동일하다. */
    @Test
    @DisplayName("승인·제공자 취소 동시 경합은 최종 CANCELLED와 전체 좌석 해제를 보장한다")
    void approvalCancellationRace() throws Exception {
        // given
        PaymentResponse paymentResponse = prepare(hold("owner", a, b), "owner");
        // when
        race(2, index -> event("event-" + index, paymentResponse, index == 0 ? PaymentEventType.APPROVED : PaymentEventType.CANCELLED));
        // then
        assertEquals("CANCELLED", text("SELECT status FROM payment"));
        assertEquals(2, number("SELECT count(*) FROM performance_seat WHERE status='AVAILABLE'"));
        assertEquals(0, count("payment_follow_up"));
        assertEquals(2, count("payment_event"));
    }

    /** 사용자 취소와 승인 경합은 승자에 맞는 전체 상태만 남긴다. */
    @Test
    @DisplayName("사용자 취소·승인 경합은 전체 확정 또는 사용자 취소와 환불 필요로 끝난다")
    void userCancellationApprovalRace() throws Exception {
        // given
        HoldResponse holdResponse = hold("owner", a, b);
        PaymentResponse paymentResponse = prepare(holdResponse, "owner");
        // when
        List<Object> results = race(2, index -> {
            if (index == 1) return event("approve", paymentResponse, PaymentEventType.APPROVED);
            try { holdCancellationService.cancel("owner", holdResponse.holdId()); return "cancelled"; }
            catch (ApiException apiException) { return apiException.code(); }
        });
        // then
        if (results.get(0) == ErrorCode.HOLD_ALREADY_CONFIRMED) {
            assertEquals(2, number("SELECT count(*) FROM performance_seat WHERE status='SOLD'"));
            assertEquals(0, count("payment_follow_up"));
        } else {
            assertEquals("cancelled", results.get(0));
            assertEquals(2, number("SELECT count(*) FROM performance_seat WHERE status='AVAILABLE'"));
            assertEquals(1, count("payment_follow_up"));
        }
        assertEquals("APPROVED", text("SELECT status FROM payment"));
    }

    /** 이전 선점 승인과 신규 재선점이 같은 좌석 집합을 동시에 얻을 수 없다. */
    @Test
    @DisplayName("만료 후 승인·역순 재선점 경합은 한 소유자만 남기고 부분 판매를 만들지 않는다")
    void lateApprovalReholdRace() throws Exception {
        // given
        HoldResponse holdResponse = hold("old", a, b);
        PaymentResponse paymentResponse = prepare(holdResponse, "old");
        doReturn(holdResponse.expiresAt()).when(databaseOperations).now();
        // when
        List<Object> results = race(2, index -> index == 0 ? event("approved", paymentResponse, PaymentEventType.APPROVED)
                : holdService.create("new", "new", new CreateHoldRequest(performanceId, List.of(b, a))));
        // then
        PaymentEventResponse paymentEventResponse = (PaymentEventResponse) results.get(0);
        HoldResult holdResult = (HoldResult) results.get(1);
        assertEquals(1, number("SELECT count(DISTINCT current_hold_id) FROM performance_seat"));
        if (paymentEventResponse.processingResult() == ProcessingResult.HOLD_CONFIRMED) {
            assertEquals(ErrorCode.SEAT_UNAVAILABLE, holdResult.error());
            assertEquals(2, number("SELECT count(*) FROM performance_seat WHERE status='SOLD'"));
        } else {
            assertNotNull(holdResult.hold());
            assertEquals(ReasonCode.SEAT_UNAVAILABLE, paymentEventResponse.reasonCode());
            assertEquals(2, number("SELECT count(*) FROM performance_seat WHERE status='HELD'"));
        }
    }

    /** 후속 조치 저장 실패는 승인 사실·이벤트·선점 변경까지 되돌린다. */
    @Test
    @DisplayName("환불 필요 기록 저장 실패는 전체 롤백하며 같은 이벤트 ID로 재시도할 수 있다")
    void followUpFailureRollsBackEntireEvent() throws Exception {
        // given
        HoldResponse holdResponse = hold("owner", a, b);
        PaymentResponse paymentResponse = prepare(holdResponse, "owner");
        doReturn(holdResponse.expiresAt().plusSeconds(300)).when(databaseOperations).now();
        jdbcTemplate.execute("ALTER TABLE payment_follow_up ADD CONSTRAINT injected_failure CHECK (payment_id < 0)");
        try {
            // when & then
            postEvent(request("event", paymentResponse, PaymentEventType.APPROVED), 500, "INTERNAL_ERROR");
            assertEquals("PENDING", text("SELECT status FROM payment"));
            assertEquals("HELD", text("SELECT status FROM seat_hold"));
            assertEquals(2, number("SELECT count(*) FROM performance_seat WHERE status='HELD'"));
            assertEquals(0, count("payment_event"));
            assertEquals(0, count("payment_follow_up"));
        } finally { jdbcTemplate.execute("ALTER TABLE payment_follow_up DROP CONSTRAINT injected_failure"); }
        // when & then
        assertEquals(ProcessingResult.FOLLOW_UP_REQUIRED, event("event", paymentResponse, PaymentEventType.APPROVED).processingResult());
    }

    /** 커밋 시점의 지연 제약 위반도 수신 성공으로 응답하지 않는다. */
    @Test
    @DisplayName("커밋 실패는 승인·판매·이벤트를 롤백하고 HTTP 성공을 반환하지 않는다")
    void commitFailureRollsBackApproval() throws Exception {
        // given
        PaymentResponse paymentResponse = prepare(hold("owner", a, b), "owner");
        jdbcTemplate.execute("CREATE TABLE commit_target(event_id VARCHAR PRIMARY KEY)");
        jdbcTemplate.execute("ALTER TABLE payment_event ADD CONSTRAINT commit_failure FOREIGN KEY(event_id) REFERENCES commit_target(event_id) DEFERRABLE INITIALLY DEFERRED");
        try {
            // when & then
            postEvent(request("event", paymentResponse, PaymentEventType.APPROVED), 500, "INTERNAL_ERROR");
            assertEquals("PENDING", text("SELECT status FROM payment"));
            assertEquals(2, number("SELECT count(*) FROM performance_seat WHERE status='HELD'"));
            assertEquals(0, count("payment_event"));
        } finally {
            jdbcTemplate.execute("ALTER TABLE payment_event DROP CONSTRAINT commit_failure");
            jdbcTemplate.execute("DROP TABLE commit_target");
        }
        // when & then
        assertEquals(ProcessingResult.HOLD_CONFIRMED, event("event", paymentResponse, PaymentEventType.APPROVED).processingResult());
    }

    /** 좌석 잠금 대기 이후의 시각이 승인 판단 기준이다. */
    @Test
    @DisplayName("승인은 좌석 잠금 대기 후 상한을 다시 판단해 환불 필요를 기록한다")
    void approvalDecisionUsesTimeAfterLock() throws Exception {
        // given
        HoldResponse holdResponse = hold("owner", a);
        PaymentResponse paymentResponse = prepare(holdResponse, "owner");
        doReturn(holdResponse.expiresAt().minusNanos(1000)).when(databaseOperations).now();
        Future<PaymentEventResponse> future;
        try (Connection connection = lockedSeat(a)) {
            int blocker = backendPid(connection);
            // when
            future = executorService.submit(() -> event("event", paymentResponse, PaymentEventType.APPROVED));
            awaitBlockedBy(blocker);
            doReturn(holdResponse.expiresAt().plusSeconds(300)).when(databaseOperations).now();
            connection.rollback();
        }
        // then
        assertEquals(ReasonCode.LATE_APPROVAL_WINDOW_EXCEEDED, future.get(5, TimeUnit.SECONDS).reasonCode());
        assertEquals("AVAILABLE", text("SELECT status FROM performance_seat WHERE id=?", a));
    }

    /** 잠금 초과는 이벤트 ID를 영구 거절로 점유하지 않는다. */
    @Test
    @DisplayName("결제 이벤트 잠금 초과는 503과 무변경이며 같은 ID 재시도가 가능하다")
    void eventLockTimeoutIsRetryable() throws Exception {
        // given
        PaymentResponse paymentResponse = prepare(hold("owner", a), "owner");
        holdProperties.setLockWait(Duration.ofMillis(100));
        try (Connection connection = lockedSeat(a)) {
            // when & then
            postEvent(request("event", paymentResponse, PaymentEventType.APPROVED), 503, "TEMPORARY_FAILURE");
            assertEquals("PENDING", text("SELECT status FROM payment"));
            assertEquals(0, count("payment_event"));
            connection.rollback();
        }
        // when & then
        assertEquals(ProcessingResult.HOLD_CONFIRMED, event("event", paymentResponse, PaymentEventType.APPROVED).processingResult());
    }

    /** 후속 조치의 원인이 의미상 다른 결제라면 완료 처리를 롤백한다. */
    @Test
    @DisplayName("후속 조치의 원인 결제 불일치는 내부 오류로 롤백하고 임의 완료하지 않는다")
    void invalidFollowUpSourceIsNotCompleted() throws Exception {
        // given
        HoldResponse firstHoldResponse = hold("one", a);
        HoldResponse secondHoldResponse = hold("two", b);
        PaymentResponse firstPaymentResponse = prepare(firstHoldResponse, "one");
        PaymentResponse secondPaymentResponse = prepare(secondHoldResponse, "two");
        holdCancellationService.cancel("one", firstHoldResponse.holdId());
        holdCancellationService.cancel("two", secondHoldResponse.holdId());
        event("one", firstPaymentResponse, PaymentEventType.APPROVED);
        event("two", secondPaymentResponse, PaymentEventType.APPROVED);
        jdbcTemplate.update("UPDATE payment_follow_up SET source_event_id='two' WHERE payment_id=?", firstPaymentResponse.paymentId());
        // when & then
        postEvent(request("cancel", firstPaymentResponse, PaymentEventType.CANCELLED), 500, "INTERNAL_ERROR");
        assertEquals("APPROVED", text("SELECT status FROM payment WHERE id=?", firstPaymentResponse.paymentId()));
        assertEquals(0, number("SELECT count(*) FROM payment_follow_up WHERE status='COMPLETED'"));
    }

    /** 같은 좌석의 두 과거 선점이 동시에 예외 승인을 받아도 한 결제만 판매 확정한다. */
    @Test
    @DisplayName("겹치는 두 만료 선점의 동시 승인은 단일 판매자와 한 환불 필요 결과만 남긴다")
    void twoExpiredApprovalsCannotDoubleSell() throws Exception {
        // given
        holdProperties.setHoldDuration(Duration.ofSeconds(30));
        HoldResponse firstHoldResponse = hold("one", a, b);
        PaymentResponse firstPaymentResponse = prepare(firstHoldResponse, "one");
        doReturn(firstHoldResponse.expiresAt()).when(databaseOperations).now();
        HoldResponse secondHoldResponse = hold("two", b, a);
        PaymentResponse secondPaymentResponse = prepare(secondHoldResponse, "two");
        doReturn(secondHoldResponse.expiresAt()).when(databaseOperations).now();
        // when
        List<PaymentEventResponse> paymentEventResponses = race(2, index -> event("event-" + index,
                index == 0 ? firstPaymentResponse : secondPaymentResponse, PaymentEventType.APPROVED));
        // then
        assertEquals(1, paymentEventResponses.stream().filter(paymentEventResponse -> paymentEventResponse.processingResult() == ProcessingResult.HOLD_CONFIRMED).count());
        assertEquals(1, paymentEventResponses.stream().filter(paymentEventResponse -> paymentEventResponse.reasonCode() == ReasonCode.SEAT_UNAVAILABLE).count());
        assertEquals(2, number("SELECT count(*) FROM performance_seat WHERE status='SOLD'"));
        assertEquals(1, number("SELECT count(DISTINCT current_hold_id) FROM performance_seat"));
        assertEquals(1, number("SELECT count(*) FROM seat_hold WHERE status='CONFIRMED'"));
        assertEquals(1, count("payment_follow_up"));
    }

    /** 이전 선점의 결제 취소는 현재 좌석 소유자에게 영향을 주지 않는다. */
    @Test
    @DisplayName("만료 후 제공자 취소는 새 선점 소유 좌석을 보존하고 남은 이전 소유 좌석만 해제한다")
    void providerCancellationPreservesReheldSeats() {
        // given
        HoldResponse oldHoldResponse = hold("old", a, b);
        PaymentResponse paymentResponse = prepare(oldHoldResponse, "old");
        doReturn(oldHoldResponse.expiresAt()).when(databaseOperations).now();
        HoldResponse newHoldResponse = hold("new", a);
        // when
        event("cancel", paymentResponse, PaymentEventType.CANCELLED);
        // then
        assertEquals(newHoldResponse.holdId(), number("SELECT current_hold_id FROM performance_seat WHERE id=?", a));
        assertEquals("HELD", text("SELECT status FROM performance_seat WHERE id=?", a));
        assertEquals("AVAILABLE", text("SELECT status FROM performance_seat WHERE id=?", b));
        assertEquals("EXPIRED", text("SELECT status FROM seat_hold WHERE id=?", oldHoldResponse.holdId()));
        assertEquals(0, number("SELECT count(*) FROM seat_hold WHERE user_cancelled_at IS NOT NULL"));
    }

    /** 여러 거절 사유가 겹쳐도 사용자 취소가 대표 사유가 된다. */
    @Test
    @DisplayName("사용자 취소와 지연 상한 초과가 겹치면 USER_CANCELLED 사유를 보존한다")
    void userCancellationReasonHasPriority() {
        // given
        HoldResponse holdResponse = hold("owner", a);
        PaymentResponse paymentResponse = prepare(holdResponse, "owner");
        holdCancellationService.cancel("owner", holdResponse.holdId());
        doReturn(holdResponse.expiresAt().plusSeconds(300)).when(databaseOperations).now();
        // when
        PaymentEventResponse paymentEventResponse = event("event", paymentResponse, PaymentEventType.APPROVED);
        // then
        assertEquals(ReasonCode.USER_CANCELLED, paymentEventResponse.reasonCode());
        assertEquals("USER_CANCELLED", text("SELECT reason_code FROM payment_follow_up"));
    }

    /** 정상 선점 소유권이 깨졌을 때 업무 거절로 숨기지 않는다. */
    @Test
    @DisplayName("만료 전 소유권 모순은 내부 오류로 롤백하며 환불 필요로 숨기지 않는다")
    void invalidOwnershipRollsBackInsteadOfBusinessRejection() throws Exception {
        // given
        PaymentResponse paymentResponse = prepare(hold("owner", a, b), "owner");
        jdbcTemplate.update("UPDATE performance_seat SET status='AVAILABLE',current_hold_id=NULL WHERE id=?", b);
        // when & then
        postEvent(request("event", paymentResponse, PaymentEventType.APPROVED), 500, "INTERNAL_ERROR");
        assertEquals("PENDING", text("SELECT status FROM payment"));
        assertEquals(0, count("payment_event"));
        assertEquals(0, count("payment_follow_up"));
        assertEquals("HELD", text("SELECT status FROM performance_seat WHERE id=?", a));
    }

    /** 결제 준비의 재요청은 만료나 취소 뒤에도 기존 결제를 그대로 반환한다. */
    @Test
    @DisplayName("기존 결제 준비 재요청은 선점 만료·사용자 취소 뒤에도 동일 ID와 PENDING 상태를 보존한다")
    void preparationReplaySurvivesExpiryAndUserCancellation() {
        // given
        HoldResponse holdResponse = hold("owner", a);
        PaymentResponse paymentResponse = prepare(holdResponse, "owner");
        Instant updatedAt = time("payment", "updated_at", paymentResponse.paymentId());
        doReturn(holdResponse.expiresAt()).when(databaseOperations).now();
        // when & then
        assertEquals(paymentResponse, prepare(holdResponse, "owner"));
        holdCancellationService.cancel("owner", holdResponse.holdId());
        assertEquals(paymentResponse, prepare(holdResponse, "owner"));
        assertEquals(updatedAt, time("payment", "updated_at", paymentResponse.paymentId()));
        assertEquals(1, count("payment"));
    }

    /** 결제 준비와 사용자 취소는 선점 잠금으로 직렬화한다. */
    @Test
    @DisplayName("결제 준비·사용자 취소 경합은 준비 거절 또는 하나의 PENDING 결제만 남긴다")
    void preparationCancellationRace() throws Exception {
        // given
        HoldResponse holdResponse = hold("owner", a);
        // when
        List<Object> results = race(2, index -> {
            if (index == 0) { holdCancellationService.cancel("owner", holdResponse.holdId()); return "cancelled"; }
            try { return prepare(holdResponse, "owner"); }
            catch (ApiException apiException) { return apiException.code(); }
        });
        // then
        assertEquals("CANCELLED", text("SELECT status FROM seat_hold"));
        assertEquals("AVAILABLE", text("SELECT status FROM performance_seat WHERE id=?", a));
        if (results.get(1) == ErrorCode.HOLD_NOT_PAYABLE) assertEquals(0, count("payment"));
        else {
            assertEquals(PaymentStatus.PENDING, ((PaymentResponse) results.get(1)).status());
            assertEquals(1, count("payment"));
        }
    }

    /** 판매 확정 직후의 새 선점도 원래 만료 시각만으로 판매 좌석을 가져갈 수 없다. */
    @Test
    @DisplayName("만료 1마이크로초 전 승인은 정상 확정이며 기한 뒤에도 SOLD는 재선점할 수 없다")
    void normalApprovalBeforeExpiryKeepsSoldAfterExpiry() {
        // given
        HoldResponse holdResponse = hold("owner", a, b);
        PaymentResponse paymentResponse = prepare(holdResponse, "owner");
        doReturn(holdResponse.expiresAt().minusNanos(1000)).when(databaseOperations).now();
        // when
        PaymentEventResponse paymentEventResponse = event("event", paymentResponse, PaymentEventType.APPROVED);
        // then
        assertEquals(ProcessingResult.HOLD_CONFIRMED, paymentEventResponse.processingResult());
        assertNull(paymentEventResponse.reasonCode());
        assertEquals(holdResponse.expiresAt().minusNanos(1000), time("seat_hold", "confirmed_at", holdResponse.holdId()));
        doReturn(holdResponse.expiresAt().plusSeconds(600)).when(databaseOperations).now();
        assertEquals(ErrorCode.SEAT_UNAVAILABLE, holdService.create("new", "key", new CreateHoldRequest(performanceId, List.of(a, b))).error());
    }

    /** 같은 이벤트의 앞선 처리가 커밋될 때까지 실제 DB 잠금 대기를 검증한다. */
    @Test
    @DisplayName("같은 이벤트의 미커밋 처리를 기다린 재전송은 커밋된 최초 결과를 재사용한다")
    void pendingEventReusesCommittedResult() throws Exception {
        // given
        PaymentResponse paymentResponse = prepare(hold("owner", a, b), "owner");
        var transactionStatus = jpaTransactionManager.getTransaction(new DefaultTransactionDefinition());
        Future<PaymentEventResponse> future;
        PaymentEventResponse paymentEventResponse;
        try {
            paymentEventResponse = paymentEventTransactionService.process(new PaymentEventCommand(
                    "pending", paymentResponse.paymentId(), paymentResponse.holdId(), PaymentEventType.APPROVED, Instant.parse(OCCURRED)));
            int blocker = (int) number("SELECT pg_backend_pid()");
            // when
            future = executorService.submit(() -> event("pending", paymentResponse, PaymentEventType.APPROVED));
            awaitBlockedBy(blocker);
            assertFalse(future.isDone());
            jpaTransactionManager.commit(transactionStatus);
        } finally {
            if (!transactionStatus.isCompleted()) jpaTransactionManager.rollback(transactionStatus);
        }
        // then
        assertEquals(paymentEventResponse, future.get(5, TimeUnit.SECONDS));
        assertEquals(1, count("payment_event"));
        assertEquals(2, number("SELECT count(*) FROM performance_seat WHERE status='SOLD'"));
        assertEquals(0, count("payment_follow_up"));
    }

    /** 앞선 승인 판단이 롤백되면 뒤 요청은 그 판단을 재사용하지 않는다. */
    @Test
    @DisplayName("같은 이벤트의 앞선 처리가 롤백되면 대기 요청은 새로운 판단 시각으로 환불 필요를 결정한다")
    void pendingEventReevaluatesAfterRollback() throws Exception {
        // given
        HoldResponse holdResponse = hold("owner", a, b);
        PaymentResponse paymentResponse = prepare(holdResponse, "owner");
        var transactionStatus = jpaTransactionManager.getTransaction(new DefaultTransactionDefinition());
        Future<PaymentEventResponse> future;
        try {
            assertEquals(ProcessingResult.HOLD_CONFIRMED, paymentEventTransactionService.process(new PaymentEventCommand(
                    "pending", paymentResponse.paymentId(), paymentResponse.holdId(), PaymentEventType.APPROVED, Instant.parse(OCCURRED))).processingResult());
            int blocker = (int) number("SELECT pg_backend_pid()");
            // when
            future = executorService.submit(() -> event("pending", paymentResponse, PaymentEventType.APPROVED));
            awaitBlockedBy(blocker);
            doReturn(holdResponse.expiresAt().plusSeconds(300)).when(databaseOperations).now();
        } finally {
            jpaTransactionManager.rollback(transactionStatus);
        }
        // then
        PaymentEventResponse paymentEventResponse = future.get(5, TimeUnit.SECONDS);
        assertEquals(ProcessingResult.FOLLOW_UP_REQUIRED, paymentEventResponse.processingResult());
        assertEquals(ReasonCode.LATE_APPROVAL_WINDOW_EXCEEDED, paymentEventResponse.reasonCode());
        assertEquals(1, count("payment_event"));
        assertEquals(1, count("payment_follow_up"));
        assertEquals(2, number("SELECT count(*) FROM performance_seat WHERE status='AVAILABLE'"));
        assertEquals(0, number("SELECT count(*) FROM seat_hold WHERE confirmed_at IS NOT NULL"));
    }

    /** 판매 취소 중 좌석 하나의 해제 실패가 전체 변경을 되돌리는지 검증한다. */
    @Test
    @DisplayName("제공자 취소의 좌석 해제 실패는 결제·선점·판매 좌석·이벤트를 모두 롤백한다")
    void providerCancellationReleaseFailureRollsBack() throws Exception {
        // given
        PaymentResponse paymentResponse = prepare(hold("owner", a, b), "owner");
        event("approved", paymentResponse, PaymentEventType.APPROVED);
        Instant confirmedAt = time("seat_hold", "confirmed_at", paymentResponse.holdId());
        jdbcTemplate.execute("ALTER TABLE performance_seat ADD CONSTRAINT release_failure CHECK (id <> " + b + " OR status <> 'AVAILABLE')");
        try {
            // when & then
            postEvent(request("cancel", paymentResponse, PaymentEventType.CANCELLED), 500, "INTERNAL_ERROR");
            assertEquals("APPROVED", text("SELECT status FROM payment"));
            assertEquals("CONFIRMED", text("SELECT status FROM seat_hold"));
            assertEquals(2, number("SELECT count(*) FROM performance_seat WHERE status='SOLD'"));
            assertEquals(1, count("payment_event"));
        } finally { jdbcTemplate.execute("ALTER TABLE performance_seat DROP CONSTRAINT release_failure"); }
        // when
        event("cancel", paymentResponse, PaymentEventType.CANCELLED);
        // then
        assertEquals("CANCELLED", text("SELECT status FROM payment"));
        assertEquals(2, number("SELECT count(*) FROM performance_seat WHERE status='AVAILABLE'"));
        assertEquals(confirmedAt, time("seat_hold", "confirmed_at", paymentResponse.holdId()));
    }

    /** 후속 조치 완료 실패가 결제 취소와 이벤트까지 롤백되는지 검증한다. */
    @Test
    @DisplayName("환불 완료 기록 실패는 제공자 취소를 롤백하고 재시도 후 최초 원인과 완료 시각을 보존한다")
    void followUpCompletionFailureRollsBack() throws Exception {
        // given
        HoldResponse holdResponse = hold("owner", a);
        PaymentResponse paymentResponse = prepare(holdResponse, "owner");
        holdCancellationService.cancel("owner", holdResponse.holdId());
        event("approved", paymentResponse, PaymentEventType.APPROVED);
        jdbcTemplate.execute("ALTER TABLE payment_follow_up ADD CONSTRAINT completion_failure CHECK (status <> 'COMPLETED')");
        try {
            // when & then
            postEvent(request("cancel", paymentResponse, PaymentEventType.CANCELLED), 500, "INTERNAL_ERROR");
            assertEquals("APPROVED", text("SELECT status FROM payment"));
            assertEquals("REQUIRED", text("SELECT status FROM payment_follow_up"));
            assertEquals(1, count("payment_event"));
            assertEquals(0, number("SELECT count(*) FROM payment_follow_up WHERE completed_at IS NOT NULL"));
        } finally { jdbcTemplate.execute("ALTER TABLE payment_follow_up DROP CONSTRAINT completion_failure"); }
        // when
        event("cancel", paymentResponse, PaymentEventType.CANCELLED);
        long followUpId = number("SELECT id FROM payment_follow_up");
        Instant completedAt = time("payment_follow_up", "completed_at", followUpId);
        event("cancel-repeat", paymentResponse, PaymentEventType.CANCELLED);
        // then
        assertEquals("COMPLETED", text("SELECT status FROM payment_follow_up"));
        assertEquals("approved", text("SELECT source_event_id FROM payment_follow_up"));
        assertEquals(completedAt, time("payment_follow_up", "completed_at", followUpId));
        assertEquals(completedAt, time("payment_follow_up", "updated_at", followUpId));
        assertEquals(1, count("payment_follow_up"));
    }

    /** 독립적인 테스트 선점을 실제 서비스로 생성한다. */
    private HoldResponse hold(String userId, Long... ids) {
        return holdService.create(userId, UUID.randomUUID().toString(), new CreateHoldRequest(performanceId, List.of(ids))).hold();
    }
    /** 테스트 대상 선점에 실제 준비 서비스를 호출한다. */
    private PaymentResponse prepare(HoldResponse holdResponse, String userId) { return paymentPreparationService.prepare(userId, holdResponse.holdId()); }
    /** 동일한 제공자 발생 시각으로 이벤트 입력을 구성한다. */
    private PaymentEventRequest request(String eventId, PaymentResponse paymentResponse, PaymentEventType paymentEventType) {
        return new PaymentEventRequest(eventId, paymentResponse.paymentId(), paymentResponse.holdId(), paymentEventType, OCCURRED);
    }
    /** 트랜잭션 밖의 수신 서비스로 테스트 이벤트를 전달한다. */
    private PaymentEventResponse event(String eventId, PaymentResponse paymentResponse, PaymentEventType paymentEventType) {
        return paymentEventService.receive(request(eventId, paymentResponse, paymentEventType));
    }
    /** HTTP 오류 상태와 업무 오류 코드를 함께 검증한다. */
    private void postEvent(PaymentEventRequest paymentEventRequest, int status, String code) throws Exception {
        mockMvc.perform(post("/payments/events").contentType("application/json").content(objectMapper.writeValueAsString(paymentEventRequest)))
                .andExpect(status().is(status)).andExpect(jsonPath("$.code").value(code));
    }
    /** 동시에 출발한 각 작업의 결과를 제한 시간 내 수집한다. */
    private <T> List<T> race(int count, IntFunction<T> action) throws Exception {
        CyclicBarrier cyclicBarrier = new CyclicBarrier(count);
        List<Future<T>> futures = new ArrayList<>();
        for (int index = 0; index < count; index++) {
            int participant = index;
            futures.add(executorService.submit(() -> { cyclicBarrier.await(5, TimeUnit.SECONDS); return action.apply(participant); }));
        }
        List<T> results = new ArrayList<>();
        for (Future<T> future : futures) results.add(future.get(10, TimeUnit.SECONDS));
        return results;
    }
    /** 숫자 집계 및 생성 ID를 읽는다. */
    private long number(String sql, Object... args) { return jdbcTemplate.queryForObject(sql, Long.class, args); }
    /** 지정 테이블의 행 수를 확인한다. */
    private long count(String table) { return number("SELECT count(*) FROM " + table); }
    /** 저장된 상태·원인 문자열을 확인한다. */
    private String text(String sql, Object... args) { return jdbcTemplate.queryForObject(sql, String.class, args); }
    /** 저장 시각을 실제 시각으로 읽는다. */
    private Instant time(String table, String column, long id) { return jdbcTemplate.queryForObject("SELECT " + column + " FROM " + table + " WHERE id=?", OffsetDateTime.class, id).toInstant(); }
    /** 별도 연결이 좌석을 잠가 실제 DB 대기를 재현한다. */
    private Connection lockedSeat(long id) throws Exception {
        Connection connection = dataSource.getConnection();
        connection.setAutoCommit(false);
        try (var preparedStatement = connection.prepareStatement("SELECT id FROM performance_seat WHERE id=? FOR UPDATE")) {
            preparedStatement.setLong(1, id); preparedStatement.executeQuery().close();
        }
        return connection;
    }
    /** 잠금을 소유한 PostgreSQL 세션 ID를 조회한다. */
    private int backendPid(Connection connection) throws Exception {
        try (var statement = connection.createStatement(); var resultSet = statement.executeQuery("SELECT pg_backend_pid()")) {
            assertTrue(resultSet.next()); return resultSet.getInt(1);
        }
    }
    /** 임의 지연 대신 DB가 보고하는 실제 차단 관계를 확인한다. */
    private void awaitBlockedBy(int blocker) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            if (Boolean.TRUE.equals(jdbcTemplate.queryForObject("SELECT EXISTS(SELECT 1 FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid)))", Boolean.class, blocker))) return;
            Thread.sleep(10);
        }
        fail("PostgreSQL 잠금 대기를 확인하지 못했습니다");
    }
}
