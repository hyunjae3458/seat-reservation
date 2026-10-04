package org.example.seatreservation.paymentevent.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
import org.example.seatreservation.paymentevent.dto.*;
import org.example.seatreservation.paymentevent.service.PaymentEventService;

/** 테스트 발신자의 결제 승인·취소 완료 이벤트를 수신한다. 실제 제공자 인증은 범위 밖이다. */
@RestController
// final 의존성 주입 생성자를 Lombok으로 생성한다.
@RequiredArgsConstructor
public class PaymentEventController {
    private final PaymentEventService paymentEventService;

    /** 업무 결과 커밋 뒤 200을 반환하며 응답 결과로 좌석 확정과 환불 필요를 구분한다. */
    @PostMapping("/payments/events")
    public PaymentEventResponse receive(@RequestBody PaymentEventRequest paymentEventRequest) {
        return paymentEventService.receive(paymentEventRequest);
    }
}
