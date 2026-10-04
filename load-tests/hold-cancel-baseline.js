import http from 'k6/http';
import execution from 'k6/execution';
import {validCancellation} from './hold-cancel-contract.mjs';
import {check, fail} from 'k6';
import {Counter, Rate, Trend} from 'k6/metrics';

const fixture=JSON.parse(open('/results/fixture.json'));
const mode=fixture.mode;
const total=mode==='first'?1000:5000;
if (!['first','repeat'].includes(mode) || fixture.cases.length!==(mode==='first'?1000:200)) {
  throw new Error('취소 시험 준비 데이터 오류');
}
export const options={
  scenarios:{cancel:{executor:'shared-iterations',vus:200,iterations:total,maxDuration:'2m',gracefulStop:'15s'}},
  summaryTrendStats:['avg','min','med','max','p(95)','p(99)'],
  thresholds:{cancel_completed:[`count==${total}`],cancel_technical_failure:['rate==0'],cancel_invalid_response:['rate==0'],checks:['rate==1']},
};
const completed=new Counter('cancel_completed');
const technicalFailure=new Rate('cancel_technical_failure');
const invalidResponse=new Rate('cancel_invalid_response');
const duration=new Trend('cancel_duration',true);

// 최초 취소 시험에 만료 취소 경로가 섞이지 않도록 잔여 시간을 검사한다.
export function setup() {
  if (mode==='first' && fixture.cases.some(c=>Date.parse(c.response.expiresAt)-Date.now()<150000)) {
    fail('선점 잔여 시간이 부족하여 최초 취소 부하를 중단합니다.');
  }
}

// 최초 취소는 각 선점 한 번, 반복 취소는 기존 취소 선점마다25회 요청한다.
export default function holdCancelBaseline() {
  // given: 반복 번호로 준비된 선점을 선택한다.
  const index=execution.scenario.iterationInTest;
  const caseIndex=index%fixture.cases.length;
  const item=fixture.cases[caseIndex];
  const startedAt=new Date().toISOString();
  // when: 본인 선점을 취소한다.
  const response=http.del(`${__ENV.BASE_URL||'http://host.docker.internal:8080'}/holds/${item.response.holdId}`,null,{
    headers:{'X-User-Id':item.userId},timeout:'10s',redirects:0,
    tags:{name:'DELETE /holds/{holdId}',phase:'measure',mode},responseCallback:http.expectedStatuses(204),
  });
  // then:204와 빈 본문을 검사하며 DB 원자성은 종료 스냅샷으로 별도 대조한다.
  const correct=validCancellation(response.status,response.body);
  const technical=response.status===0 || response.status>=500;
  check(correct,{'취소 204 및 빈 본문':v=>v});
  completed.add(1);technicalFailure.add(technical);invalidResponse.add(!technical&&!correct);duration.add(response.timings.duration);
  console.log(JSON.stringify({kind:'result',index,caseIndex,holdId:item.response.holdId,mode,startedAt,
    finishedAt:new Date().toISOString(),status:response.status,outcome:correct?'correct':technical?'technical_failure':'invalid_response',
    body:response.body,durationMs:response.timings.duration,error:response.error||null}));
}
