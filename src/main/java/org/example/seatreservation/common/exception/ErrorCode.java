package org.example.seatreservation.common.exception;

import org.example.seatreservation.common.dto.ErrorResponse;

/** 선점 API의 HTTP 상태와 오류 코드 및 사용자 메시지를 정의한다. */
public enum ErrorCode {
    INVALID_REQUEST(400, "요청 형식을 확인해 주세요."),
    HOLD_NOT_PAYABLE(409, "유효한 선점에만 결제를 준비할 수 있습니다."),
    PAYMENT_NOT_FOUND(404, "결제 준비 기록이 존재하지 않습니다."),
    PAYMENT_HOLD_MISMATCH(409, "결제와 선점 연결이 일치하지 않습니다."),
    EVENT_ID_CONFLICT(409, "같은 이벤트 ID를 다른 내용에 사용할 수 없습니다."),
    HOLD_NOT_FOUND(404, "선점이 존재하지 않습니다."),
    HOLD_FORBIDDEN(403, "해당 선점의 소유자가 아닙니다."),
    HOLD_ALREADY_CONFIRMED(409, "판매 확정된 선점은 사용자 선점 취소로 취소할 수 없습니다."),
    PERFORMANCE_NOT_FOUND(404, "공연이 존재하지 않습니다."),
    SEAT_NOT_FOUND(404, "요청한 좌석이 존재하지 않습니다."),
    SEAT_PERFORMANCE_MISMATCH(409, "요청한 공연의 좌석이 아닙니다."),
    SEAT_UNAVAILABLE(409, "요청한 좌석 전체를 선점할 수 없습니다."),
    IDEMPOTENCY_KEY_REUSED(409, "같은 요청 키를 다른 내용에 사용할 수 없습니다."),
    TEMPORARY_FAILURE(503, "일시적인 오류입니다. 같은 요청으로 다시 시도해 주세요."),
    INTERNAL_ERROR(500, "요청을 처리할 수 없습니다.");

    private final int status;
    private final String message;
    /** 오류별 HTTP 상태와 메시지를 연결한다. */
    ErrorCode(int status, String message) { this.status = status; this.message = message; }
    /** 이 오류에 대응하는 HTTP 상태 코드를 반환한다. */
    public int status() { return status; }
    /** 서버 내부 예외나 SQL을 노출하지 않는 오류 응답 본문을 만든다. */
    public ErrorResponse body() { return new ErrorResponse(name(), message); }
}
