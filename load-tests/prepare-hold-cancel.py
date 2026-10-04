#!/usr/bin/env python3
"""최초 취소와 반복 취소 데이터를 준비하고 정책에 맞는 변경만 일어났는지 검사한다."""
import datetime
import importlib.util
import json
import re
import sys
from pathlib import Path

spec = importlib.util.spec_from_file_location('replay', Path(__file__).with_name('prepare-hold-replay.py'))
replay = importlib.util.module_from_spec(spec)
spec.loader.exec_module(replay)


def verify(data, fixture, cancelled):
    """요청·선점·관계·좌석의 소유와 취소 상태를 모두 대조한다."""
    cases = fixture['cases']
    assert len(data['holds']) == len(data['requests']) == len(cases)
    assert len(data['seats']) == len(data['relations']) == sum(len(c['payload']['seatIds']) for c in cases)
    holds = {h['id']:h for h in data['holds']}
    seats = {s['id']:s for s in data['seats']}
    requests = {(r['user_id'],r['idempotency_key']):r for r in data['requests']}
    for c in cases:
        h = holds[c['response']['holdId']]
        assert h['user_id'] == c['userId'] and h['status'] == ('CANCELLED' if cancelled else 'HELD')
        assert h['confirmed_at'] is None
        assert replay.instant(h['expires_at']) == replay.instant(c['response']['expiresAt'])
        assert sorted(r['performance_seat_id'] for r in data['relations'] if r['hold_id']==h['id']) == c['payload']['seatIds']
        r = requests[(c['userId'],c['key'])]
        assert r['status']=='SUCCEEDED' and r['hold_id']==h['id'] and r['request_payload']==c['payload']
        if cancelled:
            assert h['user_cancelled_at'] is not None and h['updated_at']==h['user_cancelled_at']
            assert replay.instant(h['created_at']) <= replay.instant(h['user_cancelled_at']) < replay.instant(h['expires_at'])
        else:
            assert h['user_cancelled_at'] is None
        for sid in c['payload']['seatIds']:
            assert seats[sid]['status']==('AVAILABLE' if cancelled else 'HELD')
            assert seats[sid]['current_hold_id']==(None if cancelled else h['id'])


def verify_transition(before, after, fixture):
    """최초 취소는 허용한 열만 변경하고 반복 취소는 전체 행이 불변인지 검사한다."""
    verify(after,fixture,True)
    if fixture['mode']=='repeat':
        assert before==after, '반복 취소로 DB 행 변경'
        return
    assert before['requests']==after['requests'] and before['relations']==after['relations']
    for old,new in zip(before['seats'],after['seats']):
        assert {**old,'status':'AVAILABLE','current_hold_id':None}==new
    for old,new in zip(before['holds'],after['holds']):
        assert {**old,'status':'CANCELLED','user_cancelled_at':new['user_cancelled_at'],'updated_at':new['updated_at']}==new


def main():
    """기존 데이터를 재사용하지 않고 별도 공연과 API 선점을 준비한다."""
    action, raw_directory, mode = sys.argv[1:]
    directory=Path(raw_directory)
    run_id=directory.name
    assert mode in ('first','repeat') and re.fullmatch(r'[a-zA-Z0-9-]{1,85}',run_id)
    if action=='after':
        fixture=json.loads((directory/'fixture.json').read_text())
        after=replay.snapshot(fixture['performanceId'])
        (directory/'db-after.json').write_text(json.dumps(after,ensure_ascii=False,indent=2))
        before=json.loads((directory/'db-before.json').read_text())
        verify_transition(before,after,fixture)
        print('DB 대조 통과: 취소·좌석 해제·기존 이력 보존',flush=True)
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
    print(f"새 취소 시험 공연 ID: {prepared['performanceId']}",flush=True)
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
            status,body=replay.request(directory,'DELETE',f"/holds/{body['holdId']}",user)
            assert status==204 and body is None
    (directory/'fixture.json').write_text(json.dumps(fixture,ensure_ascii=False,indent=2))
    before=replay.snapshot(prepared['performanceId'])
    (directory/'db-before.json').write_text(json.dumps(before,ensure_ascii=False,indent=2))
    verify(before,fixture,mode=='repeat')
    if mode=='first':
        assert min(replay.instant(h['expires_at']) for h in before['holds'])-datetime.datetime.now(datetime.timezone.utc).timestamp()>165, '잔여 선점 시간 부족'
    print(f'사전 검사 통과: {count}개 선점, {seats}석, 준비 요청은 측정 제외',flush=True)


if __name__=='__main__':
    main()
