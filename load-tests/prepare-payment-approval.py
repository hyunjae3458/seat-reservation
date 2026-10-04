#!/usr/bin/env python3
"""최초 승인과 동일 이벤트 재전송 데이터를 준비하고 정책에 맞는 변경만 일어났는지 검사한다."""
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


def verify(data, fixture, approved):
    """승인 전 대기 상태와 승인 후 판매·이벤트 결과를 대조한다."""
    if not approved:
        preparation.verify(data,fixture,True)
        return
    assert not data['followups']
    assert len(data['events'])==len(data['payments'])==len(data['holds'])==len(fixture['cases'])
    holds={h['id']:h for h in data['holds']}
    payments={p['id']:p for p in data['payments']}
    events={e['event_id']:e for e in data['events']}
    seats={s['id']:s for s in data['seats']}
    assert len(seats)==len(data['relations'])==sum(len(c['payload']['seatIds']) for c in fixture['cases'])
    assert len(data['requests'])==len(fixture['cases'])
    for c in fixture['cases']:
        h=holds[c['response']['holdId']];p=payments[c['payment']['paymentId']];e=events[c['event']['eventId']]
        assert h['status']=='CONFIRMED' and h['user_id']==c['userId'] and h['user_cancelled_at'] is None
        assert h['confirmed_at']==h['updated_at']==p['updated_at']
        assert replay.instant(h['created_at'])<=replay.instant(h['confirmed_at'])<replay.instant(h['expires_at'])
        assert p['status']=='APPROVED' and p['hold_id']==h['id']
        assert e['payment_id']==p['id'] and e['hold_id']==h['id'] and e['event_type']=='APPROVED'
        assert e['processing_result']=='HOLD_CONFIRMED' and e['reason_code'] is None
        assert replay.instant(e['occurred_at'])==replay.instant(c['event']['occurredAt'])
        assert replay.instant(e['received_at'])<=replay.instant(h['confirmed_at'])<=replay.instant(e['processed_at'])
        assert sorted(r['performance_seat_id'] for r in data['relations'] if r['hold_id']==h['id'])==c['payload']['seatIds']
        assert all(seats[i]['status']=='SOLD' and seats[i]['current_hold_id']==h['id'] for i in c['payload']['seatIds'])


def verify_transition(before, after, fixture):
    """최초 승인에 필요한 열만 변경하고 재전송은 전체 상태가 불변인지 확인한다."""
    verify(after,fixture,True)
    if fixture['mode']=='repeat':
        assert before==after
        return
    assert not before['events'] and before['relations']==after['relations'] and before['requests']==after['requests']
    for old,new in zip(before['seats'],after['seats']): assert {**old,'status':'SOLD'}==new
    for old,new in zip(before['holds'],after['holds']):
        assert {**old,'status':'CONFIRMED','confirmed_at':new['confirmed_at'],'updated_at':new['updated_at']}==new
    for old,new in zip(before['payments'],after['payments']):
        assert {**old,'status':'APPROVED','updated_at':new['updated_at']}==new


def verify_responses(directory, after, fixture):
    """모든 응답을 저장 이벤트 결과와 대조하고 각 이벤트의 요청 횟수를 확인한다."""
    import collections
    rows=[]
    for line in (directory/'requests.log').read_text().splitlines():
        match=re.search(r' msg=(".*")$',line)
        if match:
            row=json.loads(json.loads(match[1]))
            if row.get('kind')=='result': rows.append(row)
    total=1000 if fixture['mode']=='first' else 5000
    assert len(rows)==total and {r['index'] for r in rows}==set(range(total))
    assert set(collections.Counter(r['caseIndex'] for r in rows).values())=={1 if fixture['mode']=='first' else 25}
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
    assert mode in ('first','repeat') and re.fullmatch(r'[a-zA-Z0-9-]{1,85}',run_id)
    if action=='after':
        fixture=json.loads((directory/'fixture.json').read_text())
        after=snapshot(fixture['performanceId'])
        (directory/'db-after.json').write_text(json.dumps(after,ensure_ascii=False,indent=2))
        before=json.loads((directory/'db-before.json').read_text())
        verify_transition(before,after,fixture)
        verify_responses(directory,after,fixture)
        print('DB 대조 통과: 승인 확정·이벤트 보존',flush=True)
        return
    assert action=='prepare' and not (directory/'prepared-performance.json').exists()
    connections=replay.observer.snapshot(1)
    assert connections['database']=='seat_load_test' and connections['app_connections']>0 and not connections['wrong_db_connections']
    count=1000 if mode=='first' else 200
    seats=count*5//2
    prepared=replay.observer.query(f"""
WITH p AS (INSERT INTO performance(name) VALUES ('LOAD-{run_id}') RETURNING id),
 s AS (INSERT INTO performance_seat(performance_id,seat_number,status)
 SELECT p.id,'S'||lpad(n::text,5,'0'),'AVAILABLE' FROM p CROSS JOIN generate_series(1,{seats}) n RETURNING id)
SELECT json_build_object('performanceId',(SELECT id FROM p),'seatIds',(SELECT json_agg(id ORDER BY id) FROM s));
""")
    (directory/'prepared-performance.json').write_text(json.dumps(prepared))
    print(f"새 승인 시험 공연 ID: {prepared['performanceId']}",flush=True)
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
        event={'eventId':f'{run_id}-e{i}','paymentId':payment['paymentId'],'holdId':body['holdId'],
               'status':'APPROVED','occurredAt':datetime.datetime.now(datetime.timezone.utc).isoformat(timespec='microseconds')}
        fixture['cases'][-1]['event']=event
        if mode=='repeat':
            status,result=replay.request(directory,'POST','/payments/events',user,payload=event)
            assert status==200 and result=={'eventId':event['eventId'],'processingResult':'HOLD_CONFIRMED','reasonCode':None},(status,result)

    (directory/'fixture.json').write_text(json.dumps(fixture,ensure_ascii=False,indent=2))
    before=snapshot(prepared['performanceId'])
    (directory/'db-before.json').write_text(json.dumps(before,ensure_ascii=False,indent=2))
    verify(before,fixture,mode=='repeat')
    if mode=='first':
        assert min(replay.instant(h['expires_at']) for h in before['holds'])-datetime.datetime.now(datetime.timezone.utc).timestamp()>165, '잔여 선점 시간 부족'
    print(f'사전 검사 통과: {count}개 선점, {seats}석, 준비 요청은 측정 제외',flush=True)


if __name__=='__main__':
    main()
