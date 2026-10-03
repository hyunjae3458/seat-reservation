package org.example.seatreservation.common.exception;

import java.sql.SQLException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.transaction.TransactionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import org.example.seatreservation.common.dto.ErrorResponse;
import org.example.seatreservation.common.exception.ErrorCode;

/** 선점 처리 예외와 HTTP 입력 오류를 일관된 코드·메시지 응답으로 변환한다. */
@RestControllerAdvice
public class ApiExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    /** 선점 예외를 지정한 HTTP 상태로 응답하고 서버 오류는 원문 요청 없이 코드만 기록한다. */
    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ErrorResponse> handle(ApiException exception) {
        ErrorCode code = exception.code();
        if (code.status() >= 500) log.warn("Hold request failed: code={}", code);
        return ResponseEntity.status(code.status()).body(code.body());
    }

    /** 서비스 트랜잭션의 실행·커밋·롤백 오류를 트랜잭션 종료 후 HTTP 오류로 변환한다. */
    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    public ResponseEntity<ErrorResponse> databaseFailure(RuntimeException exception) {
        boolean temporary = exception instanceof TransientDataAccessException
                || exception instanceof DataAccessResourceFailureException
                || exception instanceof TransactionException;
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql && "55P03".equals(sql.getSQLState())) temporary = true;
        }
        return handle(new ApiException(temporary ? ErrorCode.TEMPORARY_FAILURE : ErrorCode.INTERNAL_ERROR, exception));
    }

    /** 헤더 누락·JSON 역직렬화·경로 ID 변환 오류를 저장 없는 입력 오류로 응답한다. */
    @ExceptionHandler({MissingRequestHeaderException.class, HttpMessageNotReadableException.class,
            MethodArgumentTypeMismatchException.class})
    public ResponseEntity<ErrorResponse> invalidRequest(Exception exception) {
        return ResponseEntity.badRequest().body(ErrorCode.INVALID_REQUEST.body());
    }
}
