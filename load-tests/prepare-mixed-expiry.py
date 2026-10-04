#!/usr/bin/env python3
"""독립 시험 데이터로 경합과 만료 정책을 준비하고 HTTP 결과·최종 권리를 대조한다."""
import collections
import datetime
import importlib.util
import json
import re
import sys
from pathlib import Path

spec=importlib.util.spec_from_file_location('payment','load-tests/prepare-payment-preparation.py')
payment=importlib.util.module_from_spec(spec);spec.loader.exec_module(payment)
replay=payment.replay
GROUPS={'user-cancel-vs-approve':100,'provider-cancel-vs-approve':100,'reclaim-vs-approve':100,
        'late-available':20,'window-exceeded':20,'partial-occupied':20,'refund-sticky':20,'user-cancelled':20}


def response_rows(directory):
    """k6가 기록한 케이스별 원본 응답을 읽는다."""
    result=[]
    for line in (directory/'requests.log').read_text().splitlines():
        match=re.search(r' msg=(".*")$',line)
        if match:
            row=json.loads(json.loads(match[1]))
            if row.get('kind')=='result':result.append(row)
    return result


def verify(directory,fixture,before,after):
    """케이스별 승자·전체 좌석·후속 조치 및 기존 기록 불변을 대조한다."""
    rows=response_rows(directory);assert len(rows)==400 and {r['index'] for r in rows}==set(range(400))
    assert all(r['correct'] for r in rows)
    by_index={r['index']:r for r in rows};holds={h['id']:h for h in after['holds']};seats={s['id']:s for s in after['seats']}
    payments={p['id']:p for p in after['payments']};events={e['event_id']:e for e in after['events']}
    follow={f['payment_id']:f for f in after['followups']};assert len(follow)==len(after['followups'])
    before_h={h['id']:h for h in before['holds']};before_p={p['id']:p for p in before['payments']}
    old_requests={(r['user_id'],r['idempotency_key']):r for r in before['requests']}
    new_requests={(r['user_id'],r['idempotency_key']):r for r in after['requests']}
    assert all(new_requests[k]==v for k,v in old_requests.items())
    assert all(r in after['relations'] for r in before['relations'])
    outcomes=collections.Counter();expected_events=set();expected_follow=set();new_holds=set();expected_keys=set(old_requests)
    for index,c in enumerate(fixture['cases']):
        g=c['group'];r=by_index[index]['responses'];h=holds[c['hold']['holdId']];p=payments[c['payment']['paymentId']]
        approval=r[0]['body'];result=approval['processingResult'];reason=approval['reasonCode'];outcomes[g+':'+result+':'+str(reason)]+=1
        assert p['hold_id']==h['id']
        for x in r:
            assert x['status'] not in (0,500,503)
            if x['action']=='event':
                command=c['events'][x['eventKey']];e=events[command['eventId']];expected_events.add(e['event_id'])
                assert x['status']==200 and x['body']=={'eventId':e['event_id'],'processingResult':e['processing_result'],'reasonCode':e['reason_code']}
                assert e['hold_id']==h['id'] and e['payment_id']==p['id'] and e['event_type']==command['status']
                assert replay.instant(e['occurred_at'])==replay.instant(command['occurredAt'])
        final_cancel=g in ('provider-cancel-vs-approve','partial-occupied','refund-sticky')
        confirmed=result=='HOLD_CONFIRMED'
        if final_cancel:
            assert p['status']=='CANCELLED'
            assert h['status']==('EXPIRED' if g in ('partial-occupied','refund-sticky') else 'CANCELLED')
        else:
            assert p['status']=='APPROVED'
            assert h['status']==('CONFIRMED' if confirmed else 'CANCELLED' if reason=='USER_CANCELLED' else 'EXPIRED')
        assert (h['confirmed_at'] is not None)==confirmed
        assert (h['user_cancelled_at'] is not None)==(reason=='USER_CANCELLED')
        if confirmed:
            instant=replay.instant(h['confirmed_at']);expiry=replay.instant(h['expires_at'])
            assert (expiry<=instant<expiry+300) if reason=='LATE_CONFIRMATION' else instant<expiry
        expected_owner=h['id'] if confirmed and not final_cancel else None
        expected_state='SOLD' if expected_owner else 'AVAILABLE'
        other=None
        if g=='reclaim-vs-approve':
            req=new_requests[(c['otherUser'],c['otherKey'])];expected_keys.add((c['otherUser'],c['otherKey']))
            if r[1]['status']==201:
                other=holds[r[1]['body']['holdId']];new_holds.add(other['id']);expected_owner=other['id'];expected_state='HELD'
                assert req['status']=='SUCCEEDED' and req['hold_id']==other['id'] and other['status']=='HELD'
                assert other['user_id']==c['otherUser'] and sorted(x['performance_seat_id'] for x in after['relations'] if x['hold_id']==other['id'])==c['payload']['seatIds']
            else:assert req['status']=='REJECTED' and req['rejection_code']=='SEAT_UNAVAILABLE'
        if g=='partial-occupied':other=holds[c['other']['holdId']];assert other==before_h[other['id']]
        if g=='refund-sticky':
            other=holds[c['other']['holdId']];assert other['status']=='CANCELLED' and other['user_cancelled_at'] is not None
        for sid in c['payload']['seatIds']:
            s=seats[sid]
            if g=='partial-occupied' and sid==c['payload']['seatIds'][0]:assert s['status']=='HELD' and s['current_hold_id']==other['id']
            else:assert s['status']==expected_state and s['current_hold_id']==expected_owner
        if result=='FOLLOW_UP_REQUIRED':
            f=follow[p['id']];expected_follow.add(p['id'])
            assert f['source_event_id']==c['events']['approve']['eventId'] and f['reason_code']==reason
            assert f['status']==('COMPLETED' if final_cancel else 'REQUIRED')
            assert (f['completed_at'] is not None)==final_cancel and f['requested_at'] is None
        else:assert p['id'] not in follow
        old=before_h[h['id']]
        for key in ['id','user_id','created_at','expires_at']:assert h[key]==old[key]
        assert p['id']==before_p[p['id']]['id'] and p['created_at']==before_p[p['id']]['created_at']
        assert sorted(x['performance_seat_id'] for x in after['relations'] if x['hold_id']==h['id'])==c['payload']['seatIds']
    assert set(events)==expected_events and set(follow)==expected_follow and set(new_requests)==expected_keys
    assert len(after['holds'])==len(before['holds'])+len(new_holds) and len(after['payments'])==400
    assert len(after['relations'])==len(before['relations'])+2*len(new_holds)
    assert len(after['seats'])==800
    for old,new in zip(before['seats'],after['seats']):
        assert {**old,'status':new['status'],'current_hold_id':new['current_hold_id']}==new
    summary={'cases':400,'http_requests':sum(len(r['responses']) for r in rows),'outcomes':dict(outcomes),
             'events':len(events),'followups':dict(collections.Counter(f['status'] for f in follow.values())),
             'seats':dict(collections.Counter(s['status'] for s in seats.values())), 'passed':True}
    (directory/'verification.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2));print(json.dumps(summary,ensure_ascii=False,indent=2))


def main():
    """API로 정상 선점을 만든 뒤 이 실행의 대상에만 시간 fixture를 적용한다."""
    action,raw_directory,_=sys.argv[1:];directory=Path(raw_directory);run_id=directory.name
    assert re.fullmatch(r'[a-zA-Z0-9-]{1,85}',run_id)
    if action=='after':
        fixture=json.loads((directory/'fixture.json').read_text());after=payment.snapshot(fixture['performanceId'])
        (directory/'db-after.json').write_text(json.dumps(after,ensure_ascii=False,indent=2))
        verify(directory,fixture,json.loads((directory/'db-before.json').read_text()),after);return
    assert action=='prepare' and not (directory/'prepared-performance.json').exists()
    connections=replay.observer.snapshot(1);assert connections['database']=='seat_load_test' and connections['app_connections']>0 and not connections['wrong_db_connections']
    prepared=replay.observer.query(f"""WITH p AS (INSERT INTO performance(name) VALUES ('LOAD-{run_id}') RETURNING id),
 s AS (INSERT INTO performance_seat(performance_id,seat_number,status) SELECT p.id,'S'||lpad(n::text,4,'0'),'AVAILABLE' FROM p CROSS JOIN generate_series(1,800) n RETURNING id)
 SELECT json_build_object('performanceId',(SELECT id FROM p),'seatIds',(SELECT json_agg(id ORDER BY id) FROM s));""")
    (directory/'prepared-performance.json').write_text(json.dumps(prepared));print('혼합 시험 공연 ID:',prepared['performanceId'],flush=True)
    fixture={'performanceId':prepared['performanceId'],'runId':run_id,'cases':[]};ages=[]
    for group,count in GROUPS.items():
        for _ in range(count):
            i=len(fixture['cases']);user=f'{run_id}-u{i}';payload={'performanceId':prepared['performanceId'],'seatIds':prepared['seatIds'][2*i:2*i+2]}
            status,h=replay.request(directory,'POST','/holds',user,f'{run_id}-k{i}',payload);assert status==201
            status,p=replay.request(directory,'POST',f"/holds/{h['holdId']}/payment",user);assert status==200
            c={'group':group,'userId':user,'payload':payload,'hold':h,'payment':p,'otherUser':f'{run_id}-o{i}','otherKey':f'{run_id}-ok{i}'}
            stamp=datetime.datetime.now(datetime.timezone.utc).isoformat(timespec='microseconds')
            c['events']={key:{'eventId':f'{run_id}-{key}-{i}','holdId':h['holdId'],'paymentId':p['paymentId'],'status':kind,'occurredAt':stamp} for key,kind in [('approve','APPROVED'),('approveAgain','APPROVED'),('cancel','CANCELLED')]}
            if group=='user-cancelled':assert replay.request(directory,'DELETE',f"/holds/{h['holdId']}",user)[0]==204
            if group in ('reclaim-vs-approve','partial-occupied','refund-sticky','late-available','window-exceeded'):
                ages.append((h['holdId'],240 if group=='late-available' else 301 if group=='window-exceeded' else 60))
            fixture['cases'].append(c)
    # 이 시험의 대상 ID만 변경하고 변경 전 행과 실제 시각을 보존한다.
    (directory/'db-before-clock.json').write_text(json.dumps(payment.snapshot(prepared['performanceId']),ensure_ascii=False,indent=2))
    values=','.join(f'({hid},{age})' for hid,age in ages)
    changed=replay.observer.query(f"""WITH t AS (SELECT clock_timestamp() AS now), changed AS (
 UPDATE seat_hold h SET expires_at=t.now-v.age*interval '1 second',created_at=t.now-(v.age+300)*interval '1 second'
 FROM (VALUES {values}) v(id,age),t WHERE h.id=v.id RETURNING h.id,h.created_at,h.expires_at)
 SELECT json_build_object('now',(SELECT now FROM t),'changed',(SELECT json_agg(c ORDER BY id) FROM changed c));""")
    fixture['clockPreparedAt']=changed['now'];(directory/'clock-adjustments.json').write_text(json.dumps(changed,indent=2))
    for c in fixture['cases']:
        if c['group'] in ('partial-occupied','refund-sticky'):
            status,other=replay.request(directory,'POST','/holds',c['otherUser'],c['otherKey'],{**c['payload'],'seatIds':c['payload']['seatIds'][:1]});assert status==201;c['other']=other
    before=payment.snapshot(prepared['performanceId']);assert len(before['seats'])==800 and len(before['payments'])==400 and not before['events'] and not before['followups']
    assert len(before['holds'])==440 and len(before['requests'])==440
    holds={h['id']:h for h in before['holds']};seats={s['id']:s for s in before['seats']}
    now=datetime.datetime.now(datetime.timezone.utc).timestamp()
    for c in fixture['cases']:
        h=holds[c['hold']['holdId']];g=c['group']
        if g in ('user-cancel-vs-approve','provider-cancel-vs-approve'):assert replay.instant(h['expires_at'])-now>60
        if g in ('reclaim-vs-approve','partial-occupied','refund-sticky','late-available'):assert 0<now-replay.instant(h['expires_at'])<260
        if g=='window-exceeded':assert now-replay.instant(h['expires_at'])>=300
        for sid in c['payload']['seatIds']:
            s=seats[sid]
            if g=='user-cancelled':assert s['status']=='AVAILABLE' and s['current_hold_id'] is None
            elif g in ('partial-occupied','refund-sticky') and sid==c['payload']['seatIds'][0]:assert s['current_hold_id']==c['other']['holdId']
            else:assert s['status']=='HELD' and s['current_hold_id']==h['id']
    (directory/'db-before.json').write_text(json.dumps(before,ensure_ascii=False,indent=2));(directory/'fixture.json').write_text(json.dumps(fixture,ensure_ascii=False,indent=2))
    print('사전 검사 통과: 400케이스·800석, 시간 fixture/다른 소유자 확인',flush=True)


if __name__=='__main__':main()
