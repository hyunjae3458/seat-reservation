package org.example.seatreservation.paymentevent.dto;

import java.time.Instant;
import org.example.seatreservation.paymentevent.enums.*;

/** 입력 검증 후 실제 시각으로 정규화한 이벤트 내용이다. */
public record PaymentEventCommand(String eventId, long paymentId, long holdId, PaymentEventType status, Instant occurredAt) {}
