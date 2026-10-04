package org.example.seatreservation.paymentevent.dto;

import org.example.seatreservation.paymentevent.enums.*;

/** 수신 원문 시각을 문자열로 받아 오프셋·소수 정밀도를 검증하는 이벤트 입력이다. */
public record PaymentEventRequest(String eventId, Long paymentId, Long holdId, PaymentEventType status, String occurredAt) {}
