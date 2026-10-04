package org.example.seatreservation.payment.config;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** 만료 후 예외 확정 상한을 관리하며 독점 선점 기간은 연장하지 않는다. */
@ConfigurationProperties(prefix = "payment")
public class PaymentProperties {
    private Duration lateApprovalWindow = Duration.ofMinutes(5);

    /** 만료 시각부터 계산할 예외 확정 기간을 반환한다. */
    public Duration getLateApprovalWindow() { return lateApprovalWindow; }

    /** 양수이며 DB 마이크로초 정밀도로 표현 가능한 기간만 허용한다. */
    public void setLateApprovalWindow(Duration duration) {
        if (duration == null || duration.isNegative() || duration.isZero() || duration.getNano() % 1000 != 0) {
            throw new IllegalArgumentException("payment.late-approval-window must be positive with microsecond precision");
        }
        lateApprovalWindow = duration;
    }
}
