package org.example.seatreservation.common.exception;

import org.example.seatreservation.common.exception.ErrorCode;

/** 기술 오류 또는 처리 중단 사유를 HTTP 계층에 전달하는 선점 전용 예외이다. */
public class ApiException extends RuntimeException {
    private final ErrorCode code;

    /** 원인 예외가 없는 입력·정합성 오류를 생성한다. */
    public ApiException(ErrorCode code) {
        super(code.name());
        this.code = code;
    }

    /** DB·트랜잭션 오류의 원인을 유지한 채 응답용 오류 코드를 연결한다. */
    public ApiException(ErrorCode code, Throwable cause) {
        super(code.name(), cause);
        this.code = code;
    }

    /** 응답 상태와 메시지를 결정할 오류 코드를 반환한다. */
    public ErrorCode code() { return code; }
}
