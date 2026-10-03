package org.example.seatreservation.hold.service;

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
public class HoldService {
    private final HoldRepository holdRepository;
    private final HoldRequestRepository holdRequestRepository;
    private final PerformanceRepository performanceRepository;
    private final PerformanceSeatRepository performanceSeatRepository;
    private final HoldSeatRepository holdSeatRepository;
    private final DatabaseOperations databaseOperations;
    private final HoldProperties holdProperties;
    private final ObjectMapper objectMapper;

    /** 각 도메인의 저장소와 DB 시각·설정을 주입받아 READ COMMITTED 트랜잭션을 준비한다. */
    public HoldService(HoldRepository holdRepository, HoldRequestRepository holdRequestRepository, PerformanceRepository performanceRepository,
                       PerformanceSeatRepository performanceSeatRepository, HoldSeatRepository holdSeatRepository, DatabaseOperations databaseOperations,
                       HoldProperties holdProperties, ObjectMapper objectMapper) {
        this.holdRepository = holdRepository;
        this.holdRequestRepository = holdRequestRepository;
        this.performanceRepository = performanceRepository;
        this.performanceSeatRepository = performanceSeatRepository;
        this.holdSeatRepository = holdSeatRepository;
        this.databaseOperations = databaseOperations;
        this.holdProperties = holdProperties;
        this.objectMapper = objectMapper;
    }

    /** 입력 검증 후 요청 키·좌석 잠금을 확보하여 전체 선점 또는 업무 거절을 커밋한다. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public HoldResult create(String userId, String key, CreateHoldRequest input) {
        validateIdentity(userId);
        validateIdentity(key);
        HoldRequestPayload payload = normalize(input);
        databaseOperations.setLockWait(holdProperties.getLockWait().toMillis());
        boolean claimed = holdRequestRepository.claim(userId, key, objectMapper.writeValueAsString(payload)) == 1;
        HoldRequest request = holdRequestRepository.findById(new HoldRequestId(userId, key))
                .orElseThrow(() -> new ApiException(ErrorCode.INTERNAL_ERROR));
        if (!claimed) return replay(request, payload);
        if (!performanceRepository.existsById(payload.performanceId())) {
            return reject(request, ErrorCode.PERFORMANCE_NOT_FOUND, databaseOperations.now());
        }
        List<PerformanceSeat> locked = performanceSeatRepository.lockSeats(payload.seatIds());
        Instant now = databaseOperations.now();
        if (locked.size() != payload.seatIds().size()) return reject(request, ErrorCode.SEAT_NOT_FOUND, now);
        if (locked.stream().anyMatch(seat -> seat.getPerformance().getId() != payload.performanceId())) {
            return reject(request, ErrorCode.SEAT_PERFORMANCE_MISMATCH, now);
        }
        for (PerformanceSeat seat : locked) {
            if (!available(seat, now)) return reject(request, ErrorCode.SEAT_UNAVAILABLE, now);
        }
        SeatHold hold = holdRepository.save(new SeatHold(userId, now, now.plus(holdProperties.getHoldDuration())));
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
        HoldRequestPayload saved = objectMapper.readValue(request.getRequestPayload(), HoldRequestPayload.class);
        if (saved.performanceId() != payload.performanceId()
                || !saved.seatIds().stream().sorted().toList().equals(payload.seatIds())) {
            return HoldResult.rejected(ErrorCode.IDEMPOTENCY_KEY_REUSED);
        }
        return switch (request.getStatus()) {
            case SUCCEEDED -> HoldResult.success(response(request.getHold(), payload, databaseOperations.now()), true);
            case REJECTED -> HoldResult.rejected(request.getRejectionCode());
            case PROCESSING -> throw new ApiException(ErrorCode.TEMPORARY_FAILURE);
        };
    }

    /** 잠긴 좌석의 소유 관계와 만료를 확인하며 이전 선점에는 변경 잠금을 걸지 않는다. */
    private boolean available(PerformanceSeat seat, Instant now) {
        if (seat.getStatus() == SeatStatus.SOLD) return false;
        SeatHold owner = seat.getCurrentHold();
        if (seat.getStatus() == SeatStatus.AVAILABLE) {
            if (owner != null) throw new ApiException(ErrorCode.INTERNAL_ERROR);
            return true;
        }
        if (owner == null || !holdSeatRepository.existsById(new HoldSeatId(owner.getId(), seat.getId()))
                || owner.getStatus() == HoldStatus.CONFIRMED) {
            throw new ApiException(ErrorCode.INTERNAL_ERROR);
        }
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
