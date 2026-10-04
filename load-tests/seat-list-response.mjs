// 사전 DB 스냅샷과 좌석의 식별자·표시 번호·가용 상태·순서를 모두 대조한다.
export function validSeatList(body, performanceId, expected) {
  return body?.performanceId === performanceId && Array.isArray(body.seats)
    && body.seats.length === expected.length && expected.length === 1000
    && body.seats.every((seat, index) => seat.seatId === expected[index].seatId
      && seat.seatNumber === expected[index].seatNumber
      && seat.status === 'AVAILABLE' && seat.holdExpiresAt === null);
}
