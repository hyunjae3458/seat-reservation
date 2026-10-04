#!/usr/bin/env python3
"""재전송 전용 데이터를 API로 준비하고 시험 전후의 모든 대상 행을 대조한다."""
import datetime
import importlib.util
import json
import re
import sys
import urllib.error
import urllib.request
from pathlib import Path

spec = importlib.util.spec_from_file_location('observer', Path(__file__).with_name('observe-baseline.py'))
observer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(observer)


def request(directory, method, path, user, key=None, payload=None):
    """자동 재시도 없이 실제 응답을 보존한다. 응답 유실 시 별도 DB 확인이 필요하다."""
    headers = {'Content-Type':'application/json', 'X-User-Id':user}
    if key:
        headers['Idempotency-Key'] = key
    req = urllib.request.Request('http://localhost:8080'+path,
        data=json.dumps(payload).encode() if payload is not None else None,
        headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=10) as response:
            status, raw = response.status, response.read().decode()
    except urllib.error.HTTPError as error:
        status, raw = error.code, error.read().decode()
    body = json.loads(raw) if raw else None
    with (directory/'preparation-requests.jsonl').open('a') as log:
        log.write(json.dumps({'method':method,'path':path,'userId':user,'key':key,
            'payload':payload,'status':status,'body':body},ensure_ascii=False)+'\n')
    return status, body


def snapshot(performance_id):
    """대상 공연의 좌석·관계·요청·연결된 선점을 읽는다."""
    return observer.query(f"""
WITH seats AS (SELECT * FROM performance_seat WHERE performance_id={performance_id}),
 requests AS (SELECT * FROM hold_request WHERE request_payload->>'performanceId'='{performance_id}'),
 relations AS (SELECT h.* FROM hold_seat h JOIN seats s ON s.id=h.performance_seat_id),
 holds AS (SELECT * FROM seat_hold WHERE id IN (SELECT hold_id FROM relations)
           OR id IN (SELECT hold_id FROM requests WHERE hold_id IS NOT NULL))
SELECT json_build_object(
 'seats',COALESCE((SELECT json_agg(s ORDER BY id) FROM seats s),'[]'::json),
 'requests',COALESCE((SELECT json_agg(r ORDER BY user_id,idempotency_key) FROM requests r),'[]'::json),
 'relations',COALESCE((SELECT json_agg(r ORDER BY hold_id,performance_seat_id) FROM relations r),'[]'::json),
 'holds',COALESCE((SELECT json_agg(h ORDER BY id) FROM holds h),'[]'::json));
""")


def verify_fixture(data, fixture):
    """준비 응답과 DB의 권리·요청 기록을 대조한다."""
    rejected = fixture['mode'] == 'rejected-after-release'
    assert len(data['seats']) == 1000 and len(data['holds']) == 200
    assert len(data['relations']) == 500
    assert len(data['requests']) == (400 if rejected else 200)
    seats = {s['id']:s for s in data['seats']}
    requests = {(r['user_id'],r['idempotency_key']):r for r in data['requests']}
    holds = {h['id']:h for h in data['holds']}
    assert all(s['status']=='AVAILABLE' and s['current_hold_id'] is None for s in seats.values()) if rejected else sum(s['status']=='HELD' for s in seats.values())==500
    for item in fixture['cases']:
        row = requests[(item['userId'], item['key'])]
        assert row['request_payload']==item['payload']
        if rejected:
            assert row['status']=='REJECTED' and row['rejection_code']=='SEAT_UNAVAILABLE' and row['hold_id'] is None
            hold = holds[item['blockingHoldId']]
            assert hold['user_cancelled_at'] is not None and hold['status'] in ('CANCELLED','EXPIRED')
        else:
            expected = item['response']
            assert row['status']=='SUCCEEDED' and row['hold_id']==expected['holdId']
            hold = holds[expected['holdId']]
            assert hold['status']=='HELD' and hold['user_id']==item['userId']
            assert instant(hold['expires_at'])==instant(expected['expiresAt'])
            owned = sorted(r['performance_seat_id'] for r in data['relations'] if r['hold_id']==hold['id'])
            assert owned==item['payload']['seatIds']
            assert all(seats[s]['status']=='HELD' and seats[s]['current_hold_id']==hold['id'] for s in owned)
    if not rejected:
        assert min(instant(h['expires_at']) for h in holds.values())-datetime.datetime.now(datetime.timezone.utc).timestamp()>165


def instant(value):
    """DB/API 시각의 소수 자릿수를 맞춰 같은 순간인지 비교한다."""
    value = re.sub(r'\.(\d+)(?=Z|[+-]\d\d:)',lambda m:'.'+m[1][:6].ljust(6,'0'),value)
    return datetime.datetime.fromisoformat(value.replace('Z','+00:00')).timestamp()


def main():
    """실행마다 새 공연을 만들고 API 준비 후 기준 스냅샷을 저장한다."""
    action, raw_directory, mode = sys.argv[1:]
    directory = Path(raw_directory)
    run_id = directory.name
    if mode not in ('success','rejected-after-release') or not re.fullmatch(r'[a-zA-Z0-9-]{1,85}',run_id):
        raise SystemExit('잘못된 시나리오/실행ID')
    if action == 'after':
        fixture=json.loads((directory/'fixture.json').read_text())
        after=snapshot(fixture['performanceId'])
        (directory/'db-after.json').write_text(json.dumps(after,ensure_ascii=False,indent=2))
        before=json.loads((directory/'db-before.json').read_text())
        if before!=after:
            raise SystemExit('재전송 전후 DB 대상 행이 달라졌습니다.')
        print('DB 대조 통과: 선점·좌석·관계·요청 기록 모두 동일')
        return
    if action != 'prepare' or (directory/'fixture.json').exists():
        raise SystemExit('새 실행 폴더의 prepare만 허용합니다.')
    connections=observer.snapshot(1)
    if connections['database']!='seat_load_test' or connections['app_connections']<1 or connections['wrong_db_connections']:
        raise SystemExit('시험 앱 DB 연결 검사 실패')
    prepared=observer.query(f"""
WITH p AS (INSERT INTO performance(name) VALUES ('LOAD-{run_id}') RETURNING id),
 s AS (INSERT INTO performance_seat(performance_id,seat_number,status)
 SELECT p.id,'S'||lpad(n::text,4,'0'),'AVAILABLE' FROM p CROSS JOIN generate_series(1,1000) n
 RETURNING id,performance_id)
SELECT json_build_object('performanceId',(SELECT id FROM p),'seatIds',(SELECT json_agg(id ORDER BY id) FROM s));
""")
    (directory/'prepared-performance.json').write_text(json.dumps(prepared))
    pid=prepared['performanceId']
    print(f'새 재전송 시험 공연 ID: {pid}',flush=True)
    fixture={'mode':mode,'performanceId':pid,'runId':run_id,'cases':[]}
    offset=0
    for index in range(200):
        count=1+index%4
        payload={'performanceId':pid,'seatIds':prepared['seatIds'][offset:offset+count]}
        offset+=count
        user=f'{run_id}-u{index}'
        key=f'{run_id}-k{index}'
        status,body=request(directory,'POST','/holds',user,key,payload)
        assert status==201 and body['performanceId']==pid and body['seatIds']==payload['seatIds'] and body['status']=='HELD',(status,body)
        item={'userId':user,'key':key,'payload':payload,'response':body}
        if mode=='rejected-after-release':
            other=f'{run_id}-r{index}'
            status,error=request(directory,'POST','/holds',other,key,payload)
            assert status==409 and error['code']=='SEAT_UNAVAILABLE',(status,error)
            status,_=request(directory,'DELETE',f"/holds/{body['holdId']}",user)
            assert status==204,status
            item={'userId':other,'key':key,'payload':payload,'response':error,'blockingHoldId':body['holdId']}
        fixture['cases'].append(item)
    (directory/'fixture.json').write_text(json.dumps(fixture,ensure_ascii=False,indent=2))
    before=snapshot(pid)
    (directory/'db-before.json').write_text(json.dumps(before,ensure_ascii=False,indent=2))
    verify_fixture(before,fixture)
    print('준비/사전 대조 통과: 원본 요청200개, 요청당1~4석, 준비는 부하 측정에서 제외',flush=True)


if __name__=='__main__':
    main()
