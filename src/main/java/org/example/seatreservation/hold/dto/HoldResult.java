package org.example.seatreservation.hold.dto;

import org.example.seatreservation.common.exception.ErrorCode;

/** 서비스가 커밋 후 컨트롤러에 전달하는 성공 또는 업무 거절 결과이다. */
public record HoldResult(HoldResponse hold, ErrorCode error, boolean replayed) {
    /** 성공한 선점과 재전송 여부를 결과로 만든다. */
    public static HoldResult success(HoldResponse hold, boolean replayed) {
        return new HoldResult(hold, null, replayed);
    }

    /** 업무 거절을 예외 대신 결과값으로 전달하여 거절 기록을 커밋할 수 있게 한다. */
    public static HoldResult rejected(ErrorCode error) {
        return new HoldResult(null, error, false);
    }
}
