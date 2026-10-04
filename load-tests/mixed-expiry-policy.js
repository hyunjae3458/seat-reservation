import http from 'k6/http';
import execution from 'k6/execution';
import {check,fail} from 'k6';
import {Counter,Rate} from 'k6/metrics';
import {validMixedCase} from './mixed-expiry-contract.mjs';
const fixture=JSON.parse(open('/results/fixture.json'));
http.setResponseCallback(http.expectedStatuses(200,201,204,409));
const base=__ENV.BASE_URL||'http://host.docker.internal:8080';
export const options={scenarios:{mixed_expiry:{executor:'shared-iterations',vus:20,iterations:400,maxDuration:'30s',gracefulStop:'10s'}},thresholds:{mixed_completed:['count==400'],mixed_invalid:['rate==0'],mixed_technical_failure:['rate==0'],checks:['rate==1']}};
const completed=new Counter('mixed_completed'),invalid=new Rate('mixed_invalid'),technical=new Rate('mixed_technical_failure');
// 시각 준비 이후 과도한 지연으로 다른 경계가 섞이지 않도록 시작을 제한한다.
export function setup(){if(fixture.cases.length!==400||Date.now()-Date.parse(fixture.clockPreparedAt)>15000)fail('혼합 시험 fixture 수 또는 시각 준비 후 시작 지연 오류');}
// 이벤트와 사용자 API의 요청 형식 및 결과 로깅용 식별자를 함께 만든다.
function request(c,action,key){
  const params={headers:{'Content-Type':'application/json'},timeout:'10s',redirects:0,tags:{group:c.group,action}};
  if(action==='event')return {method:'POST',url:base+'/payments/events',body:JSON.stringify(c.events[key]),params,eventKey:key,action};
  params.headers['X-User-Id']=action==='cancel-other'?c.otherUser:c.userId;
  if(action==='claim'){params.headers['X-User-Id']=c.otherUser;params.headers['Idempotency-Key']=c.otherKey;return {method:'POST',url:base+'/holds',body:JSON.stringify({...c.payload,seatIds:[...c.payload.seatIds].reverse()}),params,action};}
  return {method:'DELETE',url:base+'/holds/'+(action==='cancel-other'?c.other.holdId:c.hold.holdId),params,action};
}
// HTTP 본문과 시간을 보존하며 상태코드만으로 성공을 판정하지 않는다.
function record(response,req){let body=null;try{body=response.json();}catch(_){}return {action:req.action,eventKey:req.eventKey,status:response.status,body,durationMs:response.timings.duration,error:response.error||null};}
// 같은 케이스의 두 요청을 batch로 보내되 실제 DB 잠금 획득 순서를 강제하지 않는다.
export default function mixedExpiry(){
  // given: 각 반복은 독립적인 좌석 두 개와 결제를 사용한다.
  const index=execution.scenario.iterationInTest,c=fixture.cases[index],startedAt=new Date().toISOString();let responses=[];
  const send=req=>{const r=http.request(req.method,req.url,req.body||null,req.params);responses.push(record(r,req));};
  // when: 경합은 동시 발송을 시도하고 후속 정책 흐름은 정해진 순서로 실행한다.
  if(c.group.includes('-vs-')){
    const pair=[request(c,'event','approve'),c.group==='user-cancel-vs-approve'?request(c,'cancel'):c.group==='provider-cancel-vs-approve'?request(c,'event','cancel'):request(c,'claim')];
    if(index%2)pair.reverse();
    const result=http.batch(pair.map(({method,url,body,params})=>({method,url,body,params})));
    responses=result.map((r,i)=>record(r,pair[i]));if(index%2)responses.reverse();
  }else{
    send(request(c,'event','approve'));
    if(c.group==='refund-sticky'){send(request(c,'cancel-other'));send(request(c,'event','approveAgain'));}
    if(['partial-occupied','refund-sticky'].includes(c.group))send(request(c,'event','cancel'));
  }
  // then: 허용된 결과 조합을 확인하며 최종 DB 검증은 실행 후 별도로 수행한다.
  const correct=validMixedCase(c,responses);check(correct,{'경합 결과 조합과 정책 일치':x=>x});completed.add(1);invalid.add(!correct);technical.add(responses.some(r=>r.status===0||r.status>=500));
  console.log(JSON.stringify({kind:'result',index,group:c.group,startedAt,finishedAt:new Date().toISOString(),correct,responses}));
}
