package org.example.seatreservation.holdrequest.entity;

import jakarta.persistence.*;
import java.time.Instant;
import org.hibernate.annotations.ColumnTransformer;
import org.example.seatreservation.hold.entity.SeatHold;
import org.example.seatreservation.holdrequest.enums.RequestStatus;
import org.example.seatreservation.common.exception.ErrorCode;

/** hold_request 테이블에 멱등 요청의 원문 내용과 성공·거절 결과 및 처리 시각을 저장한다. */
@Entity
@Table(name = "hold_request")
public class HoldRequest {
    @EmbeddedId
    private HoldRequestId id;
    // java에서는 문자열로 저장하고, db에서는 json으로 저장
    @Column(name = "request_payload", nullable = false, columnDefinition = "json")
    @ColumnTransformer(write = "cast(? as json)")
    private String requestPayload;
    @Enumerated(EnumType.STRING) @Column(nullable = false, length = 20)
    private RequestStatus status;
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "hold_id")
    private SeatHold hold;
    @Enumerated(EnumType.STRING) @Column(name = "rejection_code", length = 100)
    private ErrorCode rejectionCode;
    @Column(name = "rejection_details", columnDefinition = "json")
    @ColumnTransformer(write = "cast(? as json)")
    private String rejectionDetails;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
    @Column(name = "completed_at")
    private Instant completedAt;

    /** JPA가 DB의 요청 조정 결과를 복원할 때 사용한다. */
    protected HoldRequest() {}

    /** 새 선점과 완료 시각을 연결하여 성공 결과로 전환한다. */
    public void succeed(SeatHold hold, Instant completedAt) {
        this.status = RequestStatus.SUCCEEDED;
        this.hold = hold;
        this.completedAt = completedAt;
    }

    /** 업무상 거절 코드와 완료 시각을 저장하여 재요청에 같은 결과를 제공한다. */
    public void reject(ErrorCode code, Instant completedAt) {
        this.status = RequestStatus.REJECTED;
        this.rejectionCode = code;
        this.completedAt = completedAt;
    }

    /** 사용자와 요청 키을 반환한다. */
    public HoldRequestId getId() { return id; }

    /** 최초 요청 JSON을 반환한다. */
    public String getRequestPayload() { return requestPayload; }

    /** 요청 처리 상태을 반환한다. */
    public RequestStatus getStatus() { return status; }

    /** 성공한 선점을 반환한다. */
    public SeatHold getHold() { return hold; }

    /** 업무상 거절 코드을 반환한다. */
    public ErrorCode getRejectionCode() { return rejectionCode; }

    /** 부가 거절 정보 JSON을 반환한다. */
    public String getRejectionDetails() { return rejectionDetails; }

    /** 최초 접수 시각을 반환한다. */
    public Instant getCreatedAt() { return createdAt; }

    /** 처리 완료 시각을 반환한다. */
    public Instant getCompletedAt() { return completedAt; }

}
