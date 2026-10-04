import http from 'k6/http';
import execution from 'k6/execution';
import { check, fail } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';
import { SharedArray } from 'k6/data';
import { validSeatList } from './seat-list-response.mjs';

// 가용 상태가 고정된 1,000석 목록의 조회 성능을 측정한다.
export const options = {
  scenarios: { seat_list_available: { executor: 'shared-iterations', vus: 200,
    iterations: 5000, maxDuration: '2m', gracefulStop: '15s' } },
  summaryTrendStats: ['avg', 'min', 'med', 'max', 'p(95)', 'p(99)'],
  thresholds: { seat_list_completed: ['count==5000'],
    seat_list_technical_failure: ['rate==0'], seat_list_invalid_response: ['rate==0'],
    checks: ['rate==1'] },
};
const performanceId = Number(__ENV.PERFORMANCE_ID);
if (!Number.isSafeInteger(performanceId) || performanceId <= 0) {
  throw new Error('실행기에 실제 조회용 공연 ID를 지정하세요.');
}
const baseUrl = __ENV.BASE_URL || 'http://host.docker.internal:8080';
const expected = new SharedArray('expected-seats', () => JSON.parse(open('/results/db-preflight.json')).seats);
const completed = new Counter('seat_list_completed');
const success = new Counter('seat_list_success_count');
const technicalFailure = new Rate('seat_list_technical_failure');
const invalidResponse = new Rate('seat_list_invalid_response');
const duration = new Trend('seat_list_duration', true);

// JSON 오류는 실행 중단 대신 응답 검증 실패로 분류한다.
function valid(response) {
  try { return validSeatList(response.json(), performanceId, expected); }
  catch (_) { return false; }
}

// 준비 GET은 측정 지표에서 분리하고 잘못된 대상에 5,000건을 보내지 않는다.
export function setup() {
  success.add(0);
  const response = http.get(`${baseUrl}/performances/${performanceId}/seats`, {
    timeout: '10s', redirects: 0, tags: { name: 'GET seats preparation', phase: 'prepare' },
    responseCallback: http.expectedStatuses(200),
  });
  if (!check(response, { '준비: DB와 일치하는 가용 좌석 1000개': r => r.status === 200 && valid(r) })) {
    fail('준비 조회 실패. 시험 대상과 응답을 확인하세요.');
  }
}

// 반복당 GET 한 번만 보내며 응답 본문까지 확인한다. 데이터 쓰기는 하지 않는다.
export default function seatListAvailableBaseline() {
  // given: 모든 요청이 같은 가용 좌석 목록을 조회한다.
  const index = execution.scenario.iterationInTest;
  const startedAt = new Date().toISOString();
  // when: HTTP 응답 시간을 측정한다.
  const response = http.get(`${baseUrl}/performances/${performanceId}/seats`, {
    timeout: '10s', redirects: 0, tags: { name: 'GET /performances/:id/seats', phase: 'measure' },
    responseCallback: http.expectedStatuses(200),
  });
  // then: 기술 실패와 HTTP/본문 계약 위반을 구분한다.
  const technical = response.status === 0 || response.status >= 500;
  const correct = response.status === 200 && valid(response);
  check(correct, { '조회 200 및 좌석 전체 일치': value => value });
  completed.add(1);
  success.add(correct ? 1 : 0);
  technicalFailure.add(technical);
  invalidResponse.add(!technical && !correct);
  duration.add(response.timings.duration);
  console.log(JSON.stringify({ kind: 'result', index, startedAt,
    finishedAt: new Date().toISOString(), status: response.status,
    outcome: correct ? 'success' : technical ? 'technical_failure' : 'invalid_response',
    durationMs: response.timings.duration, error: response.error || null }));
}
