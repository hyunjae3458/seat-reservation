package org.example.seatreservation.payment.dto;

import org.example.seatreservation.payment.enums.PaymentStatus;

/** 같은 선점의 반복 준비에도 동일 ID와 현재 상태를 반환한다. */
public record PaymentResponse(long paymentId, long holdId, PaymentStatus status) {}
