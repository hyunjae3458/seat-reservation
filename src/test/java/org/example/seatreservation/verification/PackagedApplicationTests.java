package org.example.seatreservation.verification;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import static org.junit.jupiter.api.Assertions.*;

/** 실제 실행 JAR을 별도 JVM에서 시작·종료·재시작해 HTTP 계약과 DB 영속성을 검증한다. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("VERIFY-01 실제 JAR 실행과 재시작 후 HTTP 재현")
class PackagedApplicationTests {
    private static final String SCHEMA = "verify01_test_" + UUID.randomUUID().toString().replace("-", "");
    private static final Pattern PORT = Pattern.compile("Tomcat started on port (\\d+)");
    @Autowired DataSource dataSource;
    @Autowired JdbcTemplate jdbcTemplate;
    @Autowired ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private Process process;
    private int port;

    /** 부모 테스트 연결도 생성한 고유 스키마만 사용하도록 지정한다. */
    @DynamicPropertySource
    static void isolatedConnections(DynamicPropertyRegistry dynamicPropertyRegistry) {
        dynamicPropertyRegistry.add("spring.datasource.hikari.connection-init-sql", () -> "SET search_path TO " + SCHEMA);
    }

    /** 단일 DDL을 테스트 전용의 빈 스키마에 적용한다. */
    @BeforeAll
    void prepareSchema() throws Exception {
        try (Connection connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + SCHEMA);
            connection.setSchema(SCHEMA);
            new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).populate(connection);
        }
    }

    /** 실패하더라도 자식 JVM부터 종료한 뒤 테스트 소유 스키마만 제거한다. */
    @AfterAll
    void cleanup() throws Exception {
        stopApplication();
        try (Connection connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA " + SCHEMA + " CASCADE");
        }
    }

    /** 조회·선점·결제 준비·승인·재시작·취소·후속 조치를 실제 HTTP로 재현한다. */
    @Test
    @DisplayName("JAR 재시작 후에도 판매와 중복 결과를 보존하고 취소·환불 필요·설정 변경을 HTTP로 재현한다")
    void httpWorkflowSurvivesProcessRestart() throws Exception {
        // given: README의 샘플 데이터와 같은 공연·좌석을 고유 스키마에 준비한다.
        long performanceId = jdbcTemplate.queryForObject("INSERT INTO performance(name) VALUES ('VERIFY-01') RETURNING id", Long.class);
        List<Long> seatIds = jdbcTemplate.queryForList("INSERT INTO performance_seat(performance_id,seat_number,status) SELECT ?, 'A' || n, 'AVAILABLE' FROM generate_series(1,3) AS n RETURNING id", Long.class, performanceId);
        Map<String, Object> holdRequest = Map.of("performanceId", performanceId, "seatIds", seatIds.subList(0, 2));
        startApplication();
        try {
            // when: 기본 HTTP 포트에 의존하지 않고 모든 공개 경로를 실제 소켓으로 호출한다.
            assertEquals(3, send("GET", "/performances/" + performanceId + "/seats", null, 200, null).get("seats").size());
            JsonNode holdResponse = send("POST", "/holds", holdRequest, 201, "smoke-key");
            long holdId = holdResponse.get("holdId").asLong();
            JsonNode paymentResponse = send("POST", "/holds/" + holdId + "/payment", null, 200, null);
            long paymentId = paymentResponse.get("paymentId").asLong();
            Map<String, Object> approval = event("smoke-approval", paymentId, holdId, "APPROVED");
            JsonNode eventResponse = send("POST", "/payments/events", approval, 200, null);
            // then: 환경변수와 판매 상태를 DB 및 HTTP 양쪽에서 확인한다.
            assertEquals(120, jdbcTemplate.queryForObject("SELECT extract(epoch FROM expires_at-created_at)::int FROM seat_hold WHERE id=?", Integer.class, holdId));
            assertEquals("HOLD_CONFIRMED", eventResponse.get("processingResult").asString());
            assertEquals("SOLD", send("GET", "/performances/" + performanceId + "/seats", null, 200, null).get("seats").get(0).get("status").asString());
            // when: 첫 JVM을 완전히 종료하고 같은 DB로 새로운 JVM을 실행한다.
            stopApplication();
            startApplication();
            // then: 프로세스 메모리에 의존하지 않고 ID·기한·현재 판매 상태와 이벤트 결과를 재사용한다.
            JsonNode replay = send("POST", "/holds", holdRequest, 200, "smoke-key");
            assertEquals(holdId, replay.get("holdId").asLong());
            assertEquals(holdResponse.get("expiresAt"), replay.get("expiresAt"));
            assertEquals("CONFIRMED", replay.get("status").asString());
            assertEquals("SOLD", send("GET", "/performances/" + performanceId + "/seats", null, 200, null).get("seats").get(0).get("status").asString());
            assertEquals(eventResponse, send("POST", "/payments/events", approval, 200, null));
            assertEquals("APPROVED", send("POST", "/holds/" + holdId + "/payment", null, 200, null).get("status").asString());
            assertEquals(1, jdbcTemplate.queryForObject("SELECT count(*) FROM payment_event", Integer.class));
            // when: 제공자 취소로 판매를 해제하고 새 선점을 사용자 취소한 뒤 승인·취소를 보낸다.
            send("POST", "/payments/events", event("smoke-cancel", paymentId, holdId, "CANCELLED"), 200, null);
            JsonNode cancelledHoldResponse = send("POST", "/holds", holdRequest, 201, "cancel-key");
            long cancelledHoldId = cancelledHoldResponse.get("holdId").asLong();
            long cancelledPaymentId = send("POST", "/holds/" + cancelledHoldId + "/payment", null, 200, null).get("paymentId").asLong();
            send("DELETE", "/holds/" + cancelledHoldId, null, 204, null);
            JsonNode followUpResponse = send("POST", "/payments/events", event("follow-up", cancelledPaymentId, cancelledHoldId, "APPROVED"), 200, null);
            // then
            assertEquals("FOLLOW_UP_REQUIRED", followUpResponse.get("processingResult").asString());
            assertEquals("USER_CANCELLED", followUpResponse.get("reasonCode").asString());
            send("POST", "/payments/events", event("follow-up-cancel", cancelledPaymentId, cancelledHoldId, "CANCELLED"), 200, null);
            assertEquals("COMPLETED", jdbcTemplate.queryForObject("SELECT status FROM payment_follow_up", String.class));
            // given: 1초로 변경한 예외 확정 상한을 검사하기 위해 이 테스트의 선점만 2초 전 만료로 설정한다.
            long expiredHoldId = send("POST", "/holds", Map.of("performanceId", performanceId, "seatIds", List.of(seatIds.get(2))), 201, "expired-key").get("holdId").asLong();
            long expiredPaymentId = send("POST", "/holds/" + expiredHoldId + "/payment", null, 200, null).get("paymentId").asLong();
            jdbcTemplate.update("UPDATE seat_hold SET created_at=now()-interval '5 minutes',expires_at=now()-interval '2 seconds' WHERE id=?", expiredHoldId);
            // when
            JsonNode expiredResponse = send("POST", "/payments/events", event("expired", expiredPaymentId, expiredHoldId, "APPROVED"), 200, null);
            // then
            assertEquals("LATE_APPROVAL_WINDOW_EXCEEDED", expiredResponse.get("reasonCode").asString());
            assertEquals(0, jdbcTemplate.queryForObject("SELECT count(*) FROM performance_seat WHERE status <> 'AVAILABLE'", Integer.class));
        } finally {
            stopApplication();
        }
    }

    /** .env 기반 기본 연결을 사용하되 고유 스키마·임의 HTTP 포트로 실제 JAR을 실행한다. */
    private void startApplication() throws Exception {
        String jarLocation = System.getProperty("verification.application-jar");
        assertNotNull(jarLocation, "이 테스트는 bootJar 경로를 전달하는 Gradle test로 실행해 주세요");
        Path jarPath = Path.of(jarLocation);
        assertTrue(Files.isRegularFile(jarPath), "bootJar 산출물이 필요합니다");
        Path logPath = Files.createTempFile(Path.of("build"), "verify-process-", ".log");
        ProcessBuilder processBuilder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-jar", jarPath.toString(), "--server.address=127.0.0.1", "--server.port=0",
                "--spring.datasource.hikari.connection-init-sql=SET search_path TO " + SCHEMA);
        processBuilder.environment().put("RESERVATION_HOLD_DURATION", "120s");
        processBuilder.environment().put("PAYMENT_LATE_APPROVAL_WINDOW", "1s");
        process = processBuilder.redirectErrorStream(true).redirectOutput(logPath.toFile()).start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(40);
        while (System.nanoTime() < deadline) {
            assertTrue(process.isAlive(), "자식 JVM 시작 실패. 로그: " + logPath);
            var matcher = PORT.matcher(Files.readString(logPath));
            if (matcher.find()) { port = Integer.parseInt(matcher.group(1)); return; }
            Thread.sleep(50);
        }
        fail("자식 JVM 시작 시간 초과. 로그: " + logPath);
    }

    /** 이 테스트가 시작한 JVM만 종료하고 종료 완료를 기다린다. */
    private void stopApplication() throws Exception {
        if (process == null) return;
        process.destroy();
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            assertTrue(process.waitFor(5, TimeUnit.SECONDS), "자식 JVM 종료 실패");
        }
        process = null;
    }

    /** 실제 HTTP 상태를 확인한 뒤 응답 JSON을 읽는다. */
    private JsonNode send(String method, String path, Object body, int expectedStatus, String key) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(10)).header("X-User-Id", "smoke-owner");
        if (key != null) builder.header("Idempotency-Key", key);
        if (body != null) builder.header("Content-Type", "application/json");
        HttpRequest httpRequest = builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body))).build();
        HttpResponse<String> httpResponse = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString());
        assertEquals(expectedStatus, httpResponse.statusCode(), method + " " + path + " " + httpResponse.body());
        return objectMapper.readTree(httpResponse.body().isBlank() ? "{}" : httpResponse.body());
    }

    /** 실제 제공자 대신 재현용 이벤트의 필수 입력을 만든다. */
    private Map<String, Object> event(String eventId, long paymentId, long holdId, String status) {
        return Map.of("eventId", eventId, "paymentId", paymentId, "holdId", holdId, "status", status,
                "occurredAt", "2026-10-04T01:00:00.123456Z");
    }
}
