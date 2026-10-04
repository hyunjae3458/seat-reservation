package org.example.seatreservation.payment.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import org.example.seatreservation.payment.dto.PaymentResponse;
import org.example.seatreservation.payment.service.PaymentPreparationService;

/** 결제 준비 요청을 받아 커밋된 결제 ID와 현재 상태를 응답한다. */
@RestController
// final 의존성 주입 생성자를 Lombok으로 생성한다.
@RequiredArgsConstructor
public class PaymentController {
    private final PaymentPreparationService paymentPreparationService;

    /** 소유자의 선점에 결제를 준비하며 재요청에도 동일 결제 ID를 반환한다. */
    @PostMapping("/holds/{holdId}/payment")
    public PaymentResponse prepare(@RequestHeader("X-User-Id") String userId, @PathVariable long holdId) {
        return paymentPreparationService.prepare(userId, holdId);
    }
}
