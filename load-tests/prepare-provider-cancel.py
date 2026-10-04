#!/usr/bin/env python3
"""제공자 취소와 취소 후 늦은 승인 데이터를 준비하고 정책에 맞는 변경만 일어났는지 검사한다."""
import datetime
import importlib.util
import json
import re
import sys
from pathlib import Path

spec = importlib.util.spec_from_file_location('replay', Path(__file__).with_name('prepare-hold-replay.py'))
replay = importlib.util.module_from_spec(spec)
spec.loader.exec_module(replay)
cancel_spec=importlib.util.spec_from_file_location('cancel',Path(__file__).with_name('prepare-hold-cancel.py'))
cancel=importlib.util.module_from_spec(cancel_spec)
cancel_spec.loader.exec_module(cancel)


payment_spec=importlib.util.spec_from_file_location('preparation',Path(__file__).with_name('prepare-payment-preparation.py'))
preparation=importlib.util.module_from_spec(payment_spec)
payment_spec.loader.exec_module(preparation)
snapshot=preparation.snapshot
approval_spec=importlib.util.spec_from_file_location('approval',Path(__file__).with_name('prepare-payment-approval.py'))
approval=importlib.util.module_from_spec(approval_spec)
approval_spec.loader.exec_module(approval)


def verify(data, fixture, ended):
    """취소 상태·좌석 해제·기존 승인 이력과 이벤트 입력/결과를 대조한다."""
    mode=fixture['mode']
    if not ended and mode=='pending':
        preparation.verify(data,fixture,True)
        return
    if not ended and mode=='approved':
        adjusted={**fixture,'cases':[{**c,'event':c['approvalEvent']} for c in fixture['cases']]}
        approval.verify(data,adjusted,True)
        return
    assert not data['followups']
    count=len(fixture['cases'])
    assert len(data['holds'])==len(data['payments'])==len(data['requests'])==count
    expected_events=count*(2 if mode=='approved' or (mode=='late' and ended) else 1)
    assert len(data['events'])==expected_events
    seats={s['id']:s for s in data['seats']};holds={h['id']:h for h in data['holds']}
    payments={p['id']:p for p in data['payments']};events={e['event_id']:e for e in data['events']}
    assert len(seats)==len(data['relations'])==sum(len(c['payload']['seatIds']) for c in fixture['cases'])
    assert all(s['status']=='AVAILABLE' and s['current_hold_id'] is None for s in seats.values())
    for c in fixture['cases']:
        h=holds[c['response']['holdId']];p=payments[c['payment']['paymentId']]
        assert h['status']=='CANCELLED' and h['user_cancelled_at'] is None and h['user_id']==c['userId']
        assert p['status']=='CANCELLED' and p['hold_id']==h['id'] and h['updated_at']==p['updated_at']
        assert replay.instant(h['created_at'])<=replay.instant(h['updated_at'])<replay.instant(h['expires_at'])
        assert (h['confirmed_at'] is not None)==(mode=='approved')
        assert sorted(r['performance_seat_id'] for r in data['relations'] if r['hold_id']==h['id'])==c['payload']['seatIds']
        checks=[(c['cancelEvent'],'PAYMENT_CANCELLED',None)]
        if mode=='approved':checks.append((c['approvalEvent'],'HOLD_CONFIRMED',None))
        if mode=='late' and ended:checks.append((c['event'],'NO_CHANGE','ALREADY_CANCELLED'))
        for command,result,reason in checks:
            e=events[command['eventId']]
            assert e['payment_id']==p['id'] and e['hold_id']==h['id'] and e['event_type']==command['status']
            assert replay.instant(e['occurred_at'])==replay.instant(command['occurredAt'])
            assert e['processing_result']==result and e['reason_code']==reason
            assert replay.instant(e['received_at'])<=replay.instant(e['processed_at'])


def verify_transition(before, after, fixture):
    """취소의 허용 변경, 늦은 승인의 이벤트만 추가, 재전송 불변을 확인한다."""
    verify(after,fixture,True)
    mode=fixture['mode']
    if mode=='repeat':
        assert before==after
        return
    assert before['relations']==after['relations'] and before['requests']==after['requests']
    old_events={e['event_id']:e for e in before['events']};new_events={e['event_id']:e for e in after['events']}
    assert all(new_events[k]==v for k,v in old_events.items())
    assert set(new_events)-set(old_events)=={c['event']['eventId'] for c in fixture['cases']}
    if mode=='late':
        for key in ['holds','payments','seats','followups']:assert before[key]==after[key]
        return
    for old,new in zip(before['seats'],after['seats']):assert {**old,'status':'AVAILABLE','current_hold_id':None}==new
    for old,new in zip(before['holds'],after['holds']):assert {**old,'status':'CANCELLED','updated_at':new['updated_at']}==new
    for old,new in zip(before['payments'],after['payments']):assert {**old,'status':'CANCELLED','updated_at':new['updated_at']}==new


def verify_responses(directory, after, fixture):
    """모든 응답을 저장 이벤트 결과와 대조하고 각 이벤트의 요청 횟수를 확인한다."""
    import collections
    rows=[]
    for line in (directory/'requests.log').read_text().splitlines():
        match=re.search(r' msg=(".*")$',line)
        if match:
            row=json.loads(json.loads(match[1]))
            if row.get('kind')=='result': rows.append(row)
    total=5000 if fixture['mode']=='repeat' else 1000
    assert len(rows)==total and {r['index'] for r in rows}==set(range(total))
    assert set(collections.Counter(r['caseIndex'] for r in rows).values())=={25 if fixture['mode']=='repeat' else 1}
    events={e['event_id']:e for e in after['events']}
    for r in rows:
        e=events[fixture['cases'][r['caseIndex']]['event']['eventId']]
        assert r['status']==200 and r['outcome']=='correct'
        assert r['body']=={'eventId':e['event_id'],'processingResult':e['processing_result'],'reasonCode':e['reason_code']}


def main():
    """기존 데이터를 재사용하지 않고 별도 공연과 API 선점을 준비한다."""
    action, raw_directory, mode = sys.argv[1:]
    directory=Path(raw_directory)
    run_id=directory.name
    assert mode in ('pending','approved','repeat','late') and re.fullmatch(r'[a-zA-Z0-9-]{1,85}',run_id)
    if action=='after':
        fixture=json.loads((directory/'fixture.json').read_text())
        after=snapshot(fixture['performanceId'])
        (directory/'db-after.json').write_text(json.dumps(after,ensure_ascii=False,indent=2))
        before=json.loads((directory/'db-before.json').read_text())
        verify_transition(before,after,fixture)
        verify_responses(directory,after,fixture)
        print('DB 대조 통과: 제공자 취소·좌석 해제·이벤트 보존',flush=True)
        return
    assert action=='prepare' and not (directory/'prepared-performance.json').exists()
    connections=replay.observer.snapshot(1)
    assert connections['database']=='seat_load_test' and connections['app_connections']>0 and not connections['wrong_db_connections']
    count=200 if mode=='repeat' else 1000
    seats=count*5//2
    prepared=replay.observer.query(f"""
WITH p AS (INSERT INTO performance(name) VALUES ('LOAD-{run_id}') RETURNING id),
 s AS (INSERT INTO performance_seat(performance_id,seat_number,status)
 SELECT p.id,'S'||lpad(n::text,5,'0'),'AVAILABLE' FROM p CROSS JOIN generate_series(1,{seats}) n RETURNING id)
SELECT json_build_object('performanceId',(SELECT id FROM p),'seatIds',(SELECT json_agg(id ORDER BY id) FROM s));
""")
    (directory/'prepared-performance.json').write_text(json.dumps(prepared))
    print(f"새 제공자 취소 시험 공연 ID: {prepared['performanceId']}",flush=True)
    fixture={'mode':mode,'performanceId':prepared['performanceId'],'runId':run_id,'cases':[]}
    offset=0
    for i in range(count):
        size=1+i%4
        payload={'performanceId':prepared['performanceId'],'seatIds':prepared['seatIds'][offset:offset+size]}
        offset+=size
        user,key=f'{run_id}-u{i}',f'{run_id}-k{i}'
        status,body=replay.request(directory,'POST','/holds',user,key,payload)
        assert status==201 and body['status']=='HELD' and body['performanceId']==prepared['performanceId'] and body['seatIds']==payload['seatIds'],(status,body)
        fixture['cases'].append({'userId':user,'key':key,'payload':payload,'response':body})
        status,payment=replay.request(directory,'POST',f"/holds/{body['holdId']}/payment",user)
        assert status==200 and payment['holdId']==body['holdId'] and payment['status']=='PENDING' and payment['paymentId']>0
        fixture['cases'][-1]['payment']=payment
        approval_event={'eventId':f'{run_id}-a{i}','paymentId':payment['paymentId'],'holdId':body['holdId'],
                        'status':'APPROVED','occurredAt':datetime.datetime.now(datetime.timezone.utc).isoformat(timespec='microseconds')}
        if mode=='approved':
            status,result=replay.request(directory,'POST','/payments/events',user,payload=approval_event)
            assert status==200 and result=={'eventId':approval_event['eventId'],'processingResult':'HOLD_CONFIRMED','reasonCode':None}
        cancel_event={**approval_event,'eventId':f'{run_id}-c{i}','status':'CANCELLED',
                      'occurredAt':datetime.datetime.now(datetime.timezone.utc).isoformat(timespec='microseconds')}
        if mode in ('repeat','late'):
            status,result=replay.request(directory,'POST','/payments/events',user,payload=cancel_event)
            assert status==200 and result=={'eventId':cancel_event['eventId'],'processingResult':'PAYMENT_CANCELLED','reasonCode':None}
        fixture['cases'][-1].update(approvalEvent=approval_event,cancelEvent=cancel_event,
                                  event=approval_event if mode=='late' else cancel_event)

    (directory/'fixture.json').write_text(json.dumps(fixture,ensure_ascii=False,indent=2))
    before=snapshot(prepared['performanceId'])
    (directory/'db-before.json').write_text(json.dumps(before,ensure_ascii=False,indent=2))
    verify(before,fixture,False)
    if mode in ('pending','approved'):
        assert min(replay.instant(h['expires_at']) for h in before['holds'])-datetime.datetime.now(datetime.timezone.utc).timestamp()>165, '잔여 선점 시간 부족'
    print(f'사전 검사 통과: {count}개 선점, {seats}석, 준비 요청은 측정 제외',flush=True)


if __name__=='__main__':
    main()
