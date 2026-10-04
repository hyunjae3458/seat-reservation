import http from 'k6/http';
import execution from 'k6/execution';
import {validProviderCancel} from './provider-cancel-contract.mjs';
import {check, fail} from 'k6';
import {Counter, Rate, Trend} from 'k6/metrics';

const fixture=JSON.parse(open('/results/fixture.json'));
const mode=fixture.mode;
const total=mode==='repeat'?5000:1000;
if (!['pending','approved','repeat','late'].includes(mode) || fixture.cases.length!==(mode==='repeat'?200:1000)) {
  throw new Error('제공자 취소 이벤트 시험 준비 데이터 오류');
}
export const options={
  scenarios:{provider_cancel:{executor:'shared-iterations',vus:200,iterations:total,maxDuration:'2m',gracefulStop:'15s'}},
  summaryTrendStats:['avg','min','med','max','p(95)','p(99)'],
  thresholds:{provider_cancel_completed:[`count==${total}`],provider_cancel_technical_failure:['rate==0'],provider_cancel_invalid_response:['rate==0'],checks:['rate==1']},
};
const completed=new Counter('provider_cancel_completed');
const technicalFailure=new Rate('provider_cancel_technical_failure');
const invalidResponse=new Rate('provider_cancel_invalid_response');
const duration=new Trend('provider_cancel_duration',true);

// 최초 제공자 취소 이벤트 시험에 만료 제공자 취소 이벤트 경로가 섞이지 않도록 잔여 시간을 검사한다.
export function setup() {
  if (['pending','approved'].includes(mode) && fixture.cases.some(c=>Date.parse(c.response.expiresAt)-Date.now()<150000)) {
    fail('선점 잔여 시간이 부족하여 최초 제공자 취소 이벤트 부하를 중단합니다.');
  }
}

// 최초 제공자 취소 이벤트는 각 선점 한 번, 반복 제공자 취소 이벤트는 기존 제공자 취소 이벤트 선점마다25회 요청한다.
export default function providerCancelBaseline() {
  // given: 반복 번호로 준비된 선점을 선택한다.
  const index=execution.scenario.iterationInTest;
  const caseIndex=index%fixture.cases.length;
  const item=fixture.cases[caseIndex];
  const startedAt=new Date().toISOString();
  // when: 준비된 제공자 취소 이벤트를 전송한다.
  const response=http.post(`${__ENV.BASE_URL||'http://host.docker.internal:8080'}/payments/events`,JSON.stringify(item.event),{
    headers:{'Content-Type':'application/json'},timeout:'10s',redirects:0,
    tags:{name:'POST /payments/events',phase:'measure',mode},responseCallback:http.expectedStatuses(200),
  });
  // then:200과 이벤트 ID·확정 결과·사유를 검사하며 DB 원자성은 종료 스냅샷으로 별도 대조한다.
  let body=null;
  try {body=response.json();} catch (_) { /* 본문 파싱 실패는 계약 오류로 집계한다. */ }
  const correct=validProviderCancel(response.status,body,item,mode);
  const technical=response.status===0 || response.status>=500;
  check(correct,{'제공자 취소 이벤트 200 및 결제 계약':v=>v});
  completed.add(1);technicalFailure.add(technical);invalidResponse.add(!technical&&!correct);duration.add(response.timings.duration);
  console.log(JSON.stringify({kind:'result',index,caseIndex,holdId:item.response.holdId,mode,startedAt,
    finishedAt:new Date().toISOString(),status:response.status,outcome:correct?'correct':technical?'technical_failure':'invalid_response',
    body,durationMs:response.timings.duration,error:response.error||null}));
}
