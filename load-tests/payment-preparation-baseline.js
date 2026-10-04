import http from 'k6/http';
import execution from 'k6/execution';
import {validPaymentPreparation} from './payment-preparation-contract.mjs';
import {check, fail} from 'k6';
import {Counter, Rate, Trend} from 'k6/metrics';

const fixture=JSON.parse(open('/results/fixture.json'));
const mode=fixture.mode;
const total=mode==='first'?1000:5000;
if (!['first','repeat'].includes(mode) || fixture.cases.length!==(mode==='first'?1000:200)) {
  throw new Error('결제 준비 시험 준비 데이터 오류');
}
export const options={
  scenarios:{prepare:{executor:'shared-iterations',vus:200,iterations:total,maxDuration:'2m',gracefulStop:'15s'}},
  summaryTrendStats:['avg','min','med','max','p(95)','p(99)'],
  thresholds:{payment_preparation_completed:[`count==${total}`],payment_preparation_technical_failure:['rate==0'],payment_preparation_invalid_response:['rate==0'],checks:['rate==1']},
};
const completed=new Counter('payment_preparation_completed');
const technicalFailure=new Rate('payment_preparation_technical_failure');
const invalidResponse=new Rate('payment_preparation_invalid_response');
const duration=new Trend('payment_preparation_duration',true);

// 최초 결제 준비 시험에 만료 결제 준비 경로가 섞이지 않도록 잔여 시간을 검사한다.
export function setup() {
  if (fixture.cases.some(c=>Date.parse(c.response.expiresAt)-Date.now()<150000)) {
    fail('선점 잔여 시간이 부족하여 최초 결제 준비 부하를 중단합니다.');
  }
}

// 최초 결제 준비는 각 선점 한 번, 반복 결제 준비는 기존 결제 준비 선점마다25회 요청한다.
export default function paymentPreparationBaseline() {
  // given: 반복 번호로 준비된 선점을 선택한다.
  const index=execution.scenario.iterationInTest;
  const caseIndex=index%fixture.cases.length;
  const item=fixture.cases[caseIndex];
  const startedAt=new Date().toISOString();
  // when: 본인 선점을 결제 준비한다.
  const response=http.post(`${__ENV.BASE_URL||'http://host.docker.internal:8080'}/holds/${item.response.holdId}/payment`,null,{
    headers:{'X-User-Id':item.userId},timeout:'10s',redirects:0,
    tags:{name:'POST /holds/{holdId}/payment',phase:'measure',mode},responseCallback:http.expectedStatuses(200),
  });
  // then:200과 결제 식별자·상태을 검사하며 DB 원자성은 종료 스냅샷으로 별도 대조한다.
  let body=null;
  try {body=response.json();} catch (_) { /* 본문 파싱 실패는 계약 오류로 집계한다. */ }
  const correct=validPaymentPreparation(response.status,body,item,mode);
  const technical=response.status===0 || response.status>=500;
  check(correct,{'결제 준비 200 및 결제 계약':v=>v});
  completed.add(1);technicalFailure.add(technical);invalidResponse.add(!technical&&!correct);duration.add(response.timings.duration);
  console.log(JSON.stringify({kind:'result',index,caseIndex,holdId:item.response.holdId,mode,startedAt,
    finishedAt:new Date().toISOString(),status:response.status,outcome:correct?'correct':technical?'technical_failure':'invalid_response',
    body,durationMs:response.timings.duration,error:response.error||null}));
}
