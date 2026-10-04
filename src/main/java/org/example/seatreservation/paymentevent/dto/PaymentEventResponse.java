package org.example.seatreservation.paymentevent.dto;

import org.example.seatreservation.paymentevent.enums.*;

/** 이벤트 처리 당시 결과를 반환하며 결제 수신 성공과 예약 확정을 구분한다. */
public record PaymentEventResponse(String eventId, ProcessingResult processingResult, ReasonCode reasonCode) {}
