package org.example.seatreservation.hold.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** 프로필을 수정하지 않아도 사용할 선점 기간·잠금 대기 기본값과 설정값 검증을 제공한다. */
@ConfigurationProperties(prefix = "reservation")
public class HoldProperties {
    private Duration holdDuration = Duration.ofMinutes(5);
    private Duration lockWait = Duration.ofSeconds(3);

    /** 새 선점의 독점 기간을 반환한다. 기본값은 5분이다. */
    public Duration getHoldDuration() { return holdDuration; }
    /** 양수이고 DB 마이크로초 정밀도로 표현 가능한 선점 기간만 설정한다. */
    public void setHoldDuration(Duration value) {
        if (value == null || value.isNegative() || value.isZero() || value.getNano() % 1_000 != 0) {
            throw new IllegalArgumentException("reservation.hold-duration must be positive with microsecond precision");
        }
        holdDuration = value;
    }
    /** 개별 DB 잠금 획득 대기 한도를 반환한다. 기본값은 3초이다. */
    public Duration getLockWait() { return lockWait; }
    /** PostgreSQL이 지원하는 밀리초 범위의 잠금 대기 한도만 설정한다. */
    public void setLockWait(Duration value) {
        if (value == null || value.toMillis() < 1 || value.toMillis() > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("reservation.lock-wait must be between 1ms and 2147483647ms");
        }
        lockWait = value;
    }
}
