-- Run once against an empty schema. Existing tables are intentionally not recreated.
-- 공연: 좌석이 속하는 공연의 식별자와 표시 이름을 저장한다.
CREATE TABLE performance (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name VARCHAR NOT NULL
);

-- 선점: 사용자의 좌석 선점 상태, 독점 만료 시각과 확정·사용자 취소 이력을 저장한다.
CREATE TABLE seat_hold (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id VARCHAR NOT NULL,
    status VARCHAR NOT NULL,
    created_at TIMESTAMPTZ(6) NOT NULL,
    expires_at TIMESTAMPTZ(6) NOT NULL,
    confirmed_at TIMESTAMPTZ(6),
    user_cancelled_at TIMESTAMPTZ(6),
    updated_at TIMESTAMPTZ(6) NOT NULL,
    CONSTRAINT ck_hold_status CHECK (status IN ('HELD', 'CONFIRMED', 'EXPIRED', 'CANCELLED')),
    CONSTRAINT ck_hold_expiry CHECK (expires_at > created_at)
);

-- 공연 좌석: 공연별 좌석 번호, 현재 판매 상태와 현재 소유 선점을 저장한다.
CREATE TABLE performance_seat (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    performance_id BIGINT NOT NULL REFERENCES performance (id),
    seat_number VARCHAR NOT NULL,
    status VARCHAR NOT NULL,
    current_hold_id BIGINT REFERENCES seat_hold (id),
    CONSTRAINT uq_performance_seat_number UNIQUE (performance_id, seat_number),
    CONSTRAINT ck_seat_status CHECK (status IN ('AVAILABLE', 'HELD', 'SOLD')),
    CONSTRAINT ck_seat_owner CHECK (
        (status = 'AVAILABLE' AND current_hold_id IS NULL)
        OR (status IN ('HELD', 'SOLD') AND current_hold_id IS NOT NULL)
    )
);

-- 선점 좌석 관계: 각 선점이 요청했던 좌석 집합을 보존하며 과거 선점 이력도 유지한다.
CREATE TABLE hold_seat (
    hold_id BIGINT NOT NULL REFERENCES seat_hold (id),
    performance_seat_id BIGINT NOT NULL REFERENCES performance_seat (id),
    PRIMARY KEY (hold_id, performance_seat_id)
);

-- 선점 요청 기록: 사용자별 멱등성 키, 요청 내용과 성공·거절 결과를 보관해 재전송을 식별한다.
CREATE TABLE hold_request (
    user_id VARCHAR NOT NULL,
    idempotency_key VARCHAR NOT NULL,
    request_payload JSON NOT NULL,
    status VARCHAR NOT NULL,
    hold_id BIGINT REFERENCES seat_hold (id),
    rejection_code VARCHAR,
    rejection_details JSON,
    created_at TIMESTAMPTZ(6) NOT NULL,
    completed_at TIMESTAMPTZ(6),
    PRIMARY KEY (user_id, idempotency_key),
    CONSTRAINT ck_request_status CHECK (status IN ('PROCESSING', 'SUCCEEDED', 'REJECTED')),
    CONSTRAINT ck_request_result CHECK (
        (status = 'PROCESSING' AND hold_id IS NULL AND rejection_code IS NULL
            AND rejection_details IS NULL AND completed_at IS NULL)
        OR (status = 'SUCCEEDED' AND hold_id IS NOT NULL AND rejection_code IS NULL
            AND rejection_details IS NULL AND completed_at IS NOT NULL)
        OR (status = 'REJECTED' AND hold_id IS NULL AND rejection_code IS NOT NULL
            AND completed_at IS NOT NULL)
    )
);

-- 결제: 선점당 최대 하나의 결제 준비 기록과 현재 결제 상태를 저장한다.
CREATE TABLE payment (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    hold_id BIGINT NOT NULL REFERENCES seat_hold (id),
    status VARCHAR NOT NULL,
    created_at TIMESTAMPTZ(6) NOT NULL,
    updated_at TIMESTAMPTZ(6) NOT NULL,
    CONSTRAINT uq_payment_hold UNIQUE (hold_id),
    CONSTRAINT ck_payment_status CHECK (status IN ('PENDING', 'APPROVED', 'CANCELLED'))
);

-- 결제 이벤트: 연결 검증을 통과한 승인·취소 이벤트의 입력과 당시 처리 결과·사유를 보존한다.
CREATE TABLE payment_event (
    event_id VARCHAR PRIMARY KEY,
    payment_id BIGINT NOT NULL REFERENCES payment (id),
    hold_id BIGINT NOT NULL REFERENCES seat_hold (id),
    event_type VARCHAR NOT NULL,
    occurred_at TIMESTAMPTZ(6) NOT NULL,
    received_at TIMESTAMPTZ(6) NOT NULL,
    processed_at TIMESTAMPTZ(6) NOT NULL,
    processing_result VARCHAR NOT NULL,
    reason_code VARCHAR,
    CONSTRAINT ck_payment_event_type CHECK (event_type IN ('APPROVED', 'CANCELLED')),
    CONSTRAINT ck_payment_event_result CHECK (
        processing_result IN ('HOLD_CONFIRMED', 'FOLLOW_UP_REQUIRED', 'PAYMENT_CANCELLED', 'NO_CHANGE')
    ),
    CONSTRAINT ck_payment_event_result_reason CHECK (
        (event_type = 'APPROVED' AND processing_result = 'HOLD_CONFIRMED'
            AND (reason_code IS NULL OR reason_code = 'LATE_CONFIRMATION'))
        OR (event_type = 'APPROVED' AND processing_result = 'FOLLOW_UP_REQUIRED'
            AND reason_code IS NOT NULL
            AND reason_code IN ('USER_CANCELLED', 'LATE_APPROVAL_WINDOW_EXCEEDED', 'SEAT_UNAVAILABLE'))
        OR (event_type = 'CANCELLED' AND processing_result = 'PAYMENT_CANCELLED'
            AND reason_code IS NULL)
        OR (event_type IN ('APPROVED', 'CANCELLED') AND processing_result = 'NO_CHANGE'
            AND reason_code IS NOT NULL AND reason_code = 'ALREADY_CANCELLED')
        OR (event_type = 'APPROVED' AND processing_result = 'NO_CHANGE'
            AND reason_code IS NOT NULL AND reason_code = 'ALREADY_APPROVED')
    )
);

-- 결제 후속 조치: 좌석 확정 불가 결제의 취소·환불 필요와 완료 상태 및 최초 원인을 보관한다.
CREATE TABLE payment_follow_up (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    payment_id BIGINT NOT NULL REFERENCES payment (id),
    source_event_id VARCHAR NOT NULL REFERENCES payment_event (event_id),
    reason_code VARCHAR NOT NULL,
    status VARCHAR NOT NULL,
    created_at TIMESTAMPTZ(6) NOT NULL,
    updated_at TIMESTAMPTZ(6) NOT NULL,
    requested_at TIMESTAMPTZ(6),
    completed_at TIMESTAMPTZ(6),
    CONSTRAINT uq_follow_up_payment UNIQUE (payment_id),
    CONSTRAINT ck_follow_up_reason CHECK (
        reason_code IN ('USER_CANCELLED', 'LATE_APPROVAL_WINDOW_EXCEEDED', 'SEAT_UNAVAILABLE')
    ),
    CONSTRAINT ck_follow_up_status CHECK (status IN ('REQUIRED', 'REQUESTED', 'COMPLETED')),
    CONSTRAINT ck_follow_up_timestamps CHECK (
        (status = 'REQUIRED' AND requested_at IS NULL AND completed_at IS NULL)
        OR (status = 'REQUESTED' AND requested_at IS NOT NULL AND completed_at IS NULL)
        OR (status = 'COMPLETED' AND completed_at IS NOT NULL)
    )
);
