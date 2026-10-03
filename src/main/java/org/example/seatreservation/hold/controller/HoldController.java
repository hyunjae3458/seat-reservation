package org.example.seatreservation.hold.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.example.seatreservation.hold.service.HoldCancellationService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import org.example.seatreservation.hold.dto.CreateHoldRequest;
import org.example.seatreservation.hold.dto.HoldResult;
import org.example.seatreservation.hold.service.HoldService;

/** 외부 HTTP 요청을 선점 서비스로 전달하고 커밋된 결과를 HTTP 응답으로 변환한다. */
@RestController
// final 필드의 필수 의존성을 주입하는 생성자를 Lombok이 생성한다.
@RequiredArgsConstructor
public class HoldController {
    private final HoldService holdService;
    private final HoldCancellationService holdCancellationService;

    /** 소유자의 선점을 취소하며 최초 요청과 반복 요청 모두 본문 없는 성공을 반환한다. */
    @DeleteMapping("/holds/{holdId}")
    public ResponseEntity<Void> cancel(@RequestHeader("X-User-Id") String userId,
                                      @PathVariable long holdId) {
        holdCancellationService.cancel(userId, holdId);
        return ResponseEntity.noContent().build();
    }

    /** 사용자·요청 키·대상 좌석을 받아 신규 생성 또는 재전송 결과를 반환한다. */
    @PostMapping("/holds")
    public ResponseEntity<?> create(@RequestHeader("X-User-Id") String userId,
                                    @RequestHeader("Idempotency-Key") String key,
                                    @RequestBody CreateHoldRequest request) {
        HoldResult result = holdService.create(userId, key, request);
        if (result.error() != null) return ResponseEntity.status(result.error().status()).body(result.error().body());
        return ResponseEntity.status(result.replayed() ? 200 : 201).body(result.hold());
    }
}
