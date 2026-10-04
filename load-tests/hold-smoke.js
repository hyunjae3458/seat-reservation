import http from 'k6/http';
import { check, fail } from 'k6';

// 사용자 한 명이 한 번만 실행하는 기능 확인이다. 본 부하 성능 측정과 분리한다.
export const options = {
  vus: 1,
  iterations: 1,
  thresholds: {
    checks: ['rate==1'],
    http_req_failed: ['rate==0'],
  },
};

const baseUrl = __ENV.BASE_URL || 'http://host.docker.internal:8080';
const performanceId = Number(__ENV.PERFORMANCE_ID);

if (!Number.isSafeInteger(performanceId) || performanceId <= 0) {
  throw new Error('PERFORMANCE_ID에 LOAD-SMOKE 공연의 실제 ID를 지정하세요.');
}

// 예상하지 못한 응답 본문도 검증 실패로 표시할 수 있도록 JSON 파싱 실패를 처리한다.
function readJson(response) {
  try {
    return response.json();
  } catch (_) {
    return null;
  }
}

// 실패한 조건을 지표에 남기고 후속 요청을 중단해 원래 오류를 보존한다.
function requireCheck(condition, description, response) {
  if (!check(condition, { [description]: (value) => value })) {
    fail(`${description}: HTTP ${response.status}, body=${response.body}`);
  }
}

// 단계마다 예상 HTTP 상태를 지정한다. 409의 업무 오류 코드는 본문에서 별도 검증한다.
function postHold(payload, userId, idempotencyKey, expectedStatus, step) {
  return http.post(`${baseUrl}/holds`, payload, {
    headers: {
      'Content-Type': 'application/json',
      'X-User-Id': userId,
      'Idempotency-Key': idempotencyKey,
    },
    timeout: '10s',
    redirects: 0,
    tags: { name: 'POST /holds', step },
    responseCallback: http.expectedStatuses(expectedStatus),
  });
}

// 조회 → 최초 선점 → 동일 요청 재전송 → 다른 사용자의 경쟁 요청을 순서대로 확인한다.
export default function holdSmoke() {
  // given: 20석 확인용 공연에서 현재 가용한 좌석 하나를 선택한다.
  const seatsResponse = http.get(`${baseUrl}/performances/${performanceId}/seats`, {
    timeout: '10s',
    redirects: 0,
    tags: { name: 'GET /performances/:id/seats', step: 'prepare' },
    responseCallback: http.expectedStatuses(200),
  });
  const seatsBody = readJson(seatsResponse);
  requireCheck(seatsResponse.status === 200
    && seatsBody?.performanceId === performanceId
    && Array.isArray(seatsBody?.seats)
    && seatsBody.seats.length === 20,
  '확인용 공연 조회 200 및 20석', seatsResponse);
  const seatResponse = seatsBody.seats.find((seat) => seat.status === 'AVAILABLE');
  requireCheck(Number.isSafeInteger(seatResponse?.seatId) && seatResponse.seatId > 0,
    '가용 좌석 존재', seatsResponse);
  const payload = JSON.stringify({ performanceId, seatIds: [seatResponse.seatId] });
  const runId = `${Date.now()}-${Math.random().toString(16).slice(2)}`;
  const userId = `smoke-owner-${runId}`;
  const idempotencyKey = `smoke-create-${runId}`;

  // when: 새 키로 좌석을 선점한다.
  const createdResponse = postHold(payload, userId, idempotencyKey, 201, 'create');
  const createdBody = readJson(createdResponse);
  // then: 상태 코드와 선점 식별자·좌석·유효 기한을 확인한다.
  requireCheck(createdResponse.status === 201
    && Number.isSafeInteger(createdBody?.holdId) && createdBody.holdId > 0
    && createdBody.performanceId === performanceId
    && createdBody.status === 'HELD'
    && Array.isArray(createdBody.seatIds) && createdBody.seatIds.length === 1
    && createdBody.seatIds[0] === seatResponse.seatId
    && Date.parse(createdBody.expiresAt) > Date.now(),
  '신규 선점 201 및 유효한 선점 본문', createdResponse);

  // when: 같은 사용자·키·본문으로 재전송한다.
  const replayedResponse = postHold(payload, userId, idempotencyKey, 200, 'replay');
  const replayedBody = readJson(replayedResponse);
  // then: 같은 선점 ID·최초 만료 시각·좌석이 반환된다.
  requireCheck(replayedResponse.status === 200
    && replayedBody?.holdId === createdBody.holdId
    && replayedBody.expiresAt === createdBody.expiresAt
    && replayedBody.performanceId === performanceId
    && replayedBody.status === 'HELD'
    && JSON.stringify(replayedBody.seatIds) === JSON.stringify(createdBody.seatIds),
  '재전송 200 및 기존 선점 보존', replayedResponse);

  // when: 다른 사용자가 다른 키로 같은 좌석을 요청한다.
  const rejectedResponse = postHold(payload, `smoke-other-${runId}`,
    `smoke-conflict-${runId}`, 409, 'conflict');
  const rejectedBody = readJson(rejectedResponse);
  // then: 좌석 경쟁에 의한 거절 코드까지 확인한다.
  requireCheck(rejectedResponse.status === 409 && rejectedBody?.code === 'SEAT_UNAVAILABLE',
    '경쟁 요청 409 및 SEAT_UNAVAILABLE', rejectedResponse);

  console.log(`확인 완료: performanceId=${performanceId}, seatId=${seatResponse.seatId}, `
    + `holdId=${createdBody.holdId}, POST 상태=201 → 200 → 409`);
}
