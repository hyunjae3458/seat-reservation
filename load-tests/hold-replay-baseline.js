import http from 'k6/http';
import execution from 'k6/execution';
import { check, fail } from 'k6';
import { Counter, Rate, Trend } from 'k6/metrics';
import { validReplay } from './hold-replay-contract.mjs';

// 최초 처리 완료 요청200개를 각각25회 재전송한다. 신규 처리량과 분리한다.
const fixture = JSON.parse(open('/results/fixture.json'));
const mode = fixture.mode;
if (!['success', 'rejected-after-release'].includes(mode) || fixture.cases.length !== 200) {
  throw new Error('재전송 준비 데이터가 올바르지 않습니다.');
}
const baseUrl = __ENV.BASE_URL || 'http://host.docker.internal:8080';
export const options = {
  scenarios: { replay: { executor: 'shared-iterations', vus: 200, iterations: 5000,
    maxDuration: '2m', gracefulStop: '15s' } },
  summaryTrendStats: ['avg','min','med','max','p(95)','p(99)'],
  thresholds: { replay_completed:['count==5000'], replay_technical_failure:['rate==0'],
    replay_invalid_response:['rate==0'], checks:['rate==1'] },
};
const completed = new Counter('replay_completed');
const correctCount = new Counter('replay_correct_count');
const technicalFailure = new Rate('replay_technical_failure');
const invalidResponse = new Rate('replay_invalid_response');
const duration = new Trend('replay_duration', true);

// 성공 시험 중 만료가 섞이지 않도록 최대 실행시간보다 충분한 잔여 시간을 요구한다.
export function setup() {
  if (mode === 'success' && fixture.cases.some(c => Date.parse(c.response.expiresAt)-Date.now() < 150000)) {
    fail('기존 선점의 잔여 시간이 부족합니다. 준비 데이터를 재사용해 부하를 시작하지 않습니다.');
  }
}

// 사용자·키·본문을 그대로 유지하고 재시도 결과를 검증한다.
export default function holdReplayBaseline() {
  // given: 반복 번호를200개 원본 요청에 균등 대응한다.
  const index = execution.scenario.iterationInTest;
  const caseIndex = index % fixture.cases.length;
  const item = fixture.cases[caseIndex];
  const startedAt = new Date().toISOString();
  // when: 기존 요청을 그대로 다시 전송한다.
  const response = http.post(`${baseUrl}/holds`, JSON.stringify(item.payload), {
    headers: {'Content-Type':'application/json','X-User-Id':item.userId,'Idempotency-Key':item.key},
    timeout:'10s', redirects:0, tags:{name:'POST /holds replay',phase:'measure',mode},
    responseCallback:http.expectedStatuses(mode === 'success' ? 200 : 409),
  });
  let body = null;
  try { body = response.json(); } catch (_) { /* 본문 오류도 아래 검증에 포함한다. */ }
  // then: 정상 응답코드만이 아니라 최초 결과 보존을 검증한다.
  const correct = validReplay(response.status, body, mode, item);
  const technical = response.status === 0 || response.status >= 500;
  check(correct, {'기존 요청 결과 보존':v=>v});
  completed.add(1); correctCount.add(correct?1:0);
  technicalFailure.add(technical); invalidResponse.add(!technical && !correct);
  duration.add(response.timings.duration);
  console.log(JSON.stringify({kind:'result',index,caseIndex,mode,startedAt,
    finishedAt:new Date().toISOString(),status:response.status,
    outcome:correct?'correct':technical?'technical_failure':'invalid_response',
    durationMs:response.timings.duration,body,error:response.error||null}));
}
