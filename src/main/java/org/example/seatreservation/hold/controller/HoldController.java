package org.example.seatreservation.hold.controller;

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
public class HoldController {
    private final HoldService holdService;
    /** 선점 업무를 수행할 서비스를 주입받는다. */
    public HoldController(HoldService holdService) { this.holdService = holdService; }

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
