package org.example.seatreservation.common.dto;


/** 클라이언트에 공개할 오류 코드와 설명 메시지이다. */
public record ErrorResponse(String code, String message) {}
