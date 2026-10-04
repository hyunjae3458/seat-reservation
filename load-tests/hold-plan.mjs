// 같은 시드로 인기 구간 비율·좌석 선택·요청 순서를 재현하는 5,000건 계획을 만든다.
export function buildHoldPlan() {
  let state = 20261004;
  // 실행 환경과 무관하게 같은 난수열을 생성한다.
  function random() {
    state = (Math.imul(state, 1664525) + 1013904223) >>> 0;
    return state / 4294967296;
  }
  const plan = Array.from({ length: 5000 }, (_, index) => {
    const hot = index < 3500;
    const count = 1 + Math.floor(random() * 4);
    const offsets = [];
    while (offsets.length < count) {
      const offset = (hot ? 0 : 100) + Math.floor(random() * (hot ? 100 : 900));
      if (!offsets.includes(offset)) offsets.push(offset);
    }
    return { hot, offsets: offsets.sort((a, b) => a - b) };
  });
  for (let index = plan.length - 1; index > 0; index--) {
    const other = Math.floor(random() * (index + 1));
    [plan[index], plan[other]] = [plan[other], plan[index]];
  }
  return plan;
}

// HTTP 상태와 실제 본문을 함께 검사해 성공·업무 거절·기술 오류를 구분한다.
export function classifyHold(status, body, performanceId, seatIds) {
  if (status === 0) return 'transport_error';
  if (status === 503 && body?.code === 'TEMPORARY_FAILURE') return 'temporary_error';
  if (status >= 500 && status <= 599) return 'server_error';
  if (status === 409 && body?.code === 'SEAT_UNAVAILABLE') return 'rejected';
  if (status === 201 && Number.isSafeInteger(body?.holdId) && body.holdId > 0
      && body.performanceId === performanceId && body.status === 'HELD'
      && Number.isFinite(Date.parse(body.expiresAt)) && Array.isArray(body.seatIds)
      && JSON.stringify([...body.seatIds].sort((a, b) => a - b))
        === JSON.stringify([...seatIds].sort((a, b) => a - b))) return 'created';
  return 'unexpected';
}
