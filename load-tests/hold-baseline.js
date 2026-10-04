import http from 'k6/http';
import execution from 'k6/execution';
import { check, fail } from 'k6';
import { SharedArray } from 'k6/data';
import { Counter, Trend, Rate } from 'k6/metrics';
import { buildHoldPlan, classifyHold } from './hold-plan.mjs';

// 준비 조회와 분리된 선점 요청을 200명이 나눠 수행한다. 2분 초과는 불완전 시험이다.
export const options = {
  scenarios: {
    holds: { executor: 'shared-iterations', vus: 200, iterations: 5000,
      maxDuration: '2m', gracefulStop: '15s' },
  },
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(95)', 'p(99)'],
  thresholds: {
    hold_completed: ['count==5000'],
    hold_technical_failure: ['rate==0'],
    checks: ['rate==1'],
  },
};

const baseUrl = __ENV.BASE_URL || 'http://host.docker.internal:8080';
const performanceId = Number(__ENV.PERFORMANCE_ID);
const runId = __ENV.RUN_ID;
if (!Number.isSafeInteger(performanceId) || performanceId <= 0
    || !runId || !/^[a-zA-Z0-9-]{1,70}$/.test(runId)) {
  throw new Error('실행기를 사용해 양의 정수 PERFORMANCE_ID와 고유 RUN_ID를 전달하세요.');
}
const plan = new SharedArray('hold-plan', buildHoldPlan);
const completed = new Counter('hold_completed');
const outcomes = new Counter('hold_outcomes');
const technicalFailure = new Rate('hold_technical_failure');
const duration = new Trend('hold_duration', true);
const outcomeDurations = {
  created: new Trend('hold_created_duration', true),
  rejected: new Trend('hold_rejected_duration', true),
  temporary_error: new Trend('hold_temporary_error_duration', true),
  server_error: new Trend('hold_server_error_duration', true),
  transport_error: new Trend('hold_transport_error_duration', true),
  unexpected: new Trend('hold_unexpected_duration', true),
};
const outcomeCounts = Object.fromEntries(Object.keys(outcomeDurations)
  .map((outcome) => [outcome, new Counter(`hold_${outcome}_count`)]));

// 파싱 불가 본문도 예상 밖 결과로 집계하여 누락하지 않는다.
function readJson(response) {
  try { return response.json(); } catch (_) { return null; }
}

// 실제 API에서 좌석 ID를 가져와 준비 상태를 확인한다. 이 GET은 본 측정 POST와 구분한다.
export function setup() {
  for (const counter of Object.values(outcomeCounts)) counter.add(0);
  const response = http.get(`${baseUrl}/performances/${performanceId}/seats`, {
    timeout: '10s', redirects: 0,
    tags: { name: 'GET preparation seats', phase: 'prepare' },
    responseCallback: http.expectedStatuses(200),
  });
  const body = readJson(response);
  const valid = response.status === 200 && body?.performanceId === performanceId
    && Array.isArray(body.seats) && body.seats.length === 1000
    && body.seats.every((seat) => seat.status === 'AVAILABLE'
      && Number.isSafeInteger(seat.seatId) && /^S\d{4}$/.test(seat.seatNumber))
    && new Set(body.seats.map((seat) => seat.seatId)).size === 1000;
  if (!check(valid, { '준비 조회: 가용 좌석 1000개': (value) => value })) {
    fail(`준비 실패: HTTP ${response.status}, 공연 ${performanceId}`);
  }
  const seatIds = body.seats.sort((a, b) => a.seatNumber.localeCompare(b.seatNumber))
    .map((seat) => seat.seatId);
  console.log(JSON.stringify({ kind: 'plan', runId, performanceId, seed: 20261004, seatIds }));
  return { seatIds };
}

// 반복당 POST 한 번만 보내며 재시도·취소·조회는 섞지 않는다.
export default function holdBaseline(data) {
  // given: 전체 반복에서 유일한 번호로 고정 계획과 멱등성 키를 선택한다.
  const index = execution.scenario.iterationInTest;
  const request = plan[index];
  const seatIds = request.offsets.map((offset) => data.seatIds[offset]);
  const userId = `load-${runId}-${index}`;
  const idempotencyKey = `hold-${runId}-${index}`;
  const startedAt = new Date().toISOString();

  // when: 요청 하나의 결과를 기다린 후에만 다음 반복으로 진행한다.
  const response = http.post(`${baseUrl}/holds`, JSON.stringify({ performanceId, seatIds }), {
    headers: { 'Content-Type': 'application/json', 'X-User-Id': userId,
      'Idempotency-Key': idempotencyKey },
    timeout: '10s', redirects: 0,
    tags: { name: 'POST /holds', phase: 'measure', region: request.hot ? 'hot' : 'other' },
    responseCallback: http.expectedStatuses(201, 409),
  });
  const body = readJson(response);
  const outcome = classifyHold(response.status, body, performanceId, seatIds);
  // then: 업무 거절은 정상으로, 기술 오류와 본문 불일치는 실패로 구분한다.
  const normal = outcome === 'created' || outcome === 'rejected';
  check(normal, { '선점 성공 또는 정상 좌석 경쟁 거절': (value) => value });
  completed.add(1);
  outcomes.add(1, { outcome });
  outcomeCounts[outcome].add(1);
  technicalFailure.add(!normal);
  duration.add(response.timings.duration);
  outcomeDurations[outcome].add(response.timings.duration);
  // 고유 요청 번호는 지표 라벨로 넣지 않고 별도 로그에 저장해 DB 결과와 대조한다.
  console.log(JSON.stringify({ kind: 'result', runId, index, startedAt,
    finishedAt: new Date().toISOString(), userId, idempotencyKey, performanceId, seatIds,
    status: response.status, outcome, durationMs: response.timings.duration,
    holdId: body?.holdId ?? null, expiresAt: body?.expiresAt ?? null,
    code: body?.code ?? null, error: response.error || null }));
}
