package org.example.seatreservation.hold.service;

import lombok.RequiredArgsConstructor;
import java.time.Instant;
import tools.jackson.databind.ObjectMapper;
import org.example.seatreservation.holdrequest.entity.HoldRequestId;
import org.example.seatreservation.holdseat.entity.HoldSeatId;
import java.util.HashSet;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.example.seatreservation.common.exception.ApiException;
import org.example.seatreservation.common.exception.ErrorCode;
import org.example.seatreservation.common.persistence.DatabaseOperations;
import org.example.seatreservation.hold.config.HoldProperties;
import org.example.seatreservation.hold.dto.CreateHoldRequest;
import org.example.seatreservation.hold.dto.HoldResponse;
import org.example.seatreservation.hold.dto.HoldResult;
import org.example.seatreservation.hold.entity.SeatHold;
import org.example.seatreservation.hold.enums.HoldStatus;
import org.example.seatreservation.hold.repository.HoldRepository;
import org.example.seatreservation.holdrequest.dto.HoldRequestPayload;
import org.example.seatreservation.holdrequest.entity.HoldRequest;
import org.example.seatreservation.holdrequest.repository.HoldRequestRepository;
import org.example.seatreservation.holdseat.entity.HoldSeat;
import org.example.seatreservation.holdseat.repository.HoldSeatRepository;
import org.example.seatreservation.performance.repository.PerformanceRepository;
import org.example.seatreservation.performanceseat.entity.PerformanceSeat;
import org.example.seatreservation.performanceseat.enums.SeatStatus;
import org.example.seatreservation.performanceseat.repository.PerformanceSeatRepository;

/** 요청 멱등성, 전체 좌석 가용성 및 선점 생성을 하나의 트랜잭션으로 조정한다. */
@Service
// final 필드의 필수 의존성을 주입하는 생성자를 Lombok이 생성한다.
@RequiredArgsConstructor
public class HoldService {
    private final HoldRepository holdRepository;
    private final HoldRequestRepository holdRequestRepository;
    private final PerformanceRepository performanceRepository;
    private final PerformanceSeatRepository performanceSeatRepository;
    private final HoldSeatRepository holdSeatRepository;
    private final DatabaseOperations databaseOperations;
    private final HoldProperties holdProperties;
    private final ObjectMapper objectMapper;

    /** 입력 검증 후 요청 키·좌석 잠금을 확보하여 전체 선점 또는 업무 거절을 커밋한다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public HoldResult create(String userId, String key, CreateHoldRequest input) {
        // 유저 식별키 검증
        validateIdentity(userId);
        // 멱등성 키 검증
        validateIdentity(key);
        // 선점 좌석 정렬 및 검증
        HoldRequestPayload payload = normalize(input);
        // 락 획득 대기 시간 설정
        databaseOperations.setLockWait(holdProperties.getLockWait().toMillis());
        // 동시에 같은 키로 요청시 처리 판별 (최초 처리인지, 중복인지 처리)
        boolean claimed = holdRequestRepository.claim(userId, key, objectMapper.writeValueAsString(payload)) == 1;
        // 존재하는 요청인지 확인
        HoldRequest request = holdRequestRepository.findById(new HoldRequestId(userId, key))
                .orElseThrow(() -> new ApiException(ErrorCode.INTERNAL_ERROR));
        // 멱등성으로 인해 결과 재반환이면 replay객체 반환
        if (!claimed) return replay(request, payload);
        // 공연의 id가 존재하지 않다면 업무상 거절
        if (!performanceRepository.existsById(payload.performanceId())) {
            return reject(request, ErrorCode.PERFORMANCE_NOT_FOUND, databaseOperations.now());
        }

        // 선점 좌석들의 행을 잠금
        List<PerformanceSeat> locked = performanceSeatRepository.lockSeats(payload.seatIds());
        // 모든 좌석들의 잠금행을 얻은 시점의 데이터베이스 시간을 기록
        Instant now = databaseOperations.now();
        // 행 잠금을 얻은 좌석들의 개수와 요청의 좌석 검증
        if (locked.size() != payload.seatIds().size()) return reject(request, ErrorCode.SEAT_NOT_FOUND, now);
        if (locked.stream().anyMatch(seat -> seat.getPerformance().getId() != payload.performanceId())) {
            return reject(request, ErrorCode.SEAT_PERFORMANCE_MISMATCH, now);
        }
        // 잠금행을 얻은 좌석들의 가용성 판단
        for (PerformanceSeat seat : locked) {
            if (!available(seat, now)) return reject(request, ErrorCode.SEAT_UNAVAILABLE, now);
        }
        // 선점 만료시간을 설정하고 선점 정보 저장
        SeatHold hold = holdRepository.save(new SeatHold(userId, now, now.plus(holdProperties.getHoldDuration())));
        // 선점과 좌석들의 관계 테이블도 추가
        for (PerformanceSeat seat : locked) {
            holdSeatRepository.save(new HoldSeat(hold, seat));
            seat.assignTo(hold);
        }
        request.succeed(hold, now);
        holdRequestRepository.flush();
        return HoldResult.success(response(hold, payload, now), false);
    }

    /** 같은 키의 저장 내용을 비교하고 최초 결과 또는 기존 선점의 현재 상태를 재사용한다. */
    private HoldResult replay(HoldRequest request, HoldRequestPayload payload) {
        // json문자열을 HoldRequestPayload객체로 변환
        HoldRequestPayload saved = objectMapper.readValue(request.getRequestPayload(), HoldRequestPayload.class);
        // 멱등성으로 최초 요청과 현재 요청을 비교했을때 내용이 같은지 검증
        if (saved.performanceId() != payload.performanceId()
                || !saved.seatIds().stream().sorted().toList().equals(payload.seatIds())) {
            return HoldResult.rejected(ErrorCode.IDEMPOTENCY_KEY_REUSED);
        }
        // 선점 요청에 대한 결과 반환
        return switch (request.getStatus()) {
            case SUCCEEDED -> HoldResult.success(response(request.getHold(), payload, databaseOperations.now()), true);
            case REJECTED -> HoldResult.rejected(request.getRejectionCode());
            case PROCESSING -> throw new ApiException(ErrorCode.TEMPORARY_FAILURE);
        };
    }

    /** 잠긴 좌석의 소유 관계와 만료를 확인하며 이전 선점에는 변경 잠금을 걸지 않는다. */
    private boolean available(PerformanceSeat seat, Instant now) {
        // 이미 팔린 좌석이라면 false
        if (seat.getStatus() == SeatStatus.SOLD) return false;
        SeatHold owner = seat.getCurrentHold();
        // 현재 좌석이 가용가능하다면
        if (seat.getStatus() == SeatStatus.AVAILABLE) {
            // 소유자가 있다면 데이터 불일치 오류
            if (owner != null) throw new ApiException(ErrorCode.INTERNAL_ERROR);
            // 가용가능 반환
            return true;
        }
        // 선점이 되어있는 상태라면 소유 선점의 검증을 함.
        if (owner == null || !holdSeatRepository.existsById(new HoldSeatId(owner.getId(), seat.getId()))
                || owner.getStatus() == HoldStatus.CONFIRMED) {
            throw new ApiException(ErrorCode.INTERNAL_ERROR);
        }
        // 만료된 선점인지 아닌지 판별후 결과 반환 (만료되면 가능)
        return !now.isBefore(owner.getExpiresAt());
    }

    /** 업무상 거절을 엔티티에 반영하고 예외 없이 커밋하여 동일 요청에 재사용한다. */
    private HoldResult reject(HoldRequest request, ErrorCode code, Instant now) {
        request.reject(code, now);
        holdRequestRepository.flush();
        return HoldResult.rejected(code);
    }

    /** 저장된 최초 만료 시각과 관측 시각의 유효 상태를 응답 DTO로 변환한다. */
    private HoldResponse response(SeatHold hold, HoldRequestPayload payload, Instant now) {
        return new HoldResponse(hold.getId(), payload.performanceId(), payload.seatIds(),
                hold.effectiveStatus(now), hold.getExpiresAt());
    }

    /** 공연·좌석 ID와 중복을 검증하고 내용 비교 및 잠금에 사용할 정렬된 좌석 목록을 만든다. */
    private HoldRequestPayload normalize(CreateHoldRequest input) {
        if (input == null || input.performanceId() == null || input.performanceId() <= 0
                || input.seatIds() == null || input.seatIds().isEmpty()
                || input.seatIds().stream().anyMatch(id -> id == null || id <= 0)
                || new HashSet<>(input.seatIds()).size() != input.seatIds().size()) {
            throw new ApiException(ErrorCode.INVALID_REQUEST);
        }
        return new HoldRequestPayload(input.performanceId(), input.seatIds().stream().sorted().toList());
    }

    /** 사용자 ID와 요청 키의 길이·공백을 검증하며 입력값을 임의로 잘라내거나 변환하지 않는다. */
    private void validateIdentity(String value) {
        if (value == null || value.isBlank() || value.length() > 128 || !value.equals(value.strip())) {
            throw new ApiException(ErrorCode.INVALID_REQUEST);
        }
    }

}
