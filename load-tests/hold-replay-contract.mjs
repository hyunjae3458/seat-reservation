// 성공 재전송은 최초 권리, 거절 재전송은 최초 오류 코드가 보존되어야 한다.
export function validReplay(status, body, mode, item) {
  if (mode === 'rejected-after-release') {
    return status === 409 && body?.code === 'SEAT_UNAVAILABLE';
  }
  const expected = item.response;
  return status === 200 && body?.holdId === expected.holdId
    && body.performanceId === expected.performanceId && body.status === 'HELD'
    && body.expiresAt === expected.expiresAt && Array.isArray(body.seatIds)
    && body.seatIds.length === expected.seatIds.length
    && [...body.seatIds].sort((a,b)=>a-b).every((id,i)=>id === expected.seatIds[i]);
}
