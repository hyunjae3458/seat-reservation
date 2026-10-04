#!/usr/bin/env python3
"""최초 결제 준비와 반복 준비 데이터를 준비하고 정책에 맞는 변경만 일어났는지 검사한다."""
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


def snapshot(performance_id):
    """선점 대상 행과 연결된 결제·이벤트·후속 조치를 함께 읽는다."""
    data=replay.snapshot(performance_id)
    extra=replay.observer.query(f"""
WITH target AS (SELECT DISTINCT h.hold_id FROM hold_seat h JOIN performance_seat s ON s.id=h.performance_seat_id WHERE s.performance_id={performance_id}),
 p AS (SELECT * FROM payment WHERE hold_id IN (SELECT hold_id FROM target))
SELECT json_build_object(
 'payments',COALESCE((SELECT json_agg(x ORDER BY id) FROM p x),'[]'::json),
 'events',COALESCE((SELECT json_agg(e ORDER BY event_id) FROM payment_event e WHERE payment_id IN (SELECT id FROM p)),'[]'::json),
 'followups',COALESCE((SELECT json_agg(f ORDER BY id) FROM payment_follow_up f WHERE payment_id IN (SELECT id FROM p)),'[]'::json));
""")
    return {**data,**extra}


def verify(data, fixture, prepared):
    """선점 소유를 유지하며 선점당 대기 결제가 하나인지 검사한다."""
    cancel.verify(data,fixture,False)
    assert not data['events'] and not data['followups']
    if not prepared:
        assert not data['payments']
        return
    assert len(data['payments'])==len(fixture['cases'])
    payments={p['hold_id']:p for p in data['payments']}
    assert len(payments)==len(fixture['cases'])
    holds={h['id']:h for h in data['holds']}
    for c in fixture['cases']:
        p=payments[c['response']['holdId']]
        assert p['id']>0 and p['status']=='PENDING' and p['created_at']==p['updated_at']
        assert replay.instant(holds[p['hold_id']]['created_at'])<=replay.instant(p['created_at'])<replay.instant(holds[p['hold_id']]['expires_at'])
        if 'payment' in c:
            assert c['payment']=={'paymentId':p['id'],'holdId':p['hold_id'],'status':p['status']}


def verify_transition(before, after, fixture):
    """결제만 최초 생성되거나 기존 결과가 완전히 보존되는지 검사한다."""
    verify(after,fixture,True)
    for key in ['holds','seats','relations','requests','events','followups']:
        assert before[key]==after[key],key
    if fixture['mode']=='repeat':
        assert before==after, '반복 준비로 DB 행 변경'
    else:
        assert not before['payments']


def verify_responses(directory, after, fixture):
    """모든 응답의 결제 ID와 실제 저장 행을 대조하며 요청 분배도 검사한다."""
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
    payments={p['hold_id']:p for p in after['payments']}
    for r in rows:
        c=fixture['cases'][r['caseIndex']]
        p=payments[c['response']['holdId']]
        assert r['status']==200 and r['outcome']=='correct'
        assert r['body']=={'paymentId':p['id'],'holdId':p['hold_id'],'status':p['status']}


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
        print('DB 대조 통과: 결제 단일 생성·기존 권리 보존',flush=True)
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
    print(f"새 결제 준비 시험 공연 ID: {prepared['performanceId']}",flush=True)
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
        if mode=='repeat':
            status,payment=replay.request(directory,'POST',f"/holds/{body['holdId']}/payment",user)
            assert status==200 and payment['holdId']==body['holdId'] and payment['status']=='PENDING' and payment['paymentId']>0
            fixture['cases'][-1]['payment']=payment
    (directory/'fixture.json').write_text(json.dumps(fixture,ensure_ascii=False,indent=2))
    before=snapshot(prepared['performanceId'])
    (directory/'db-before.json').write_text(json.dumps(before,ensure_ascii=False,indent=2))
    verify(before,fixture,mode=='repeat')
    if mode in ('first','repeat'):
        assert min(replay.instant(h['expires_at']) for h in before['holds'])-datetime.datetime.now(datetime.timezone.utc).timestamp()>165, '잔여 선점 시간 부족'
    print(f'사전 검사 통과: {count}개 선점, {seats}석, 준비 요청은 측정 제외',flush=True)


if __name__=='__main__':
    main()
