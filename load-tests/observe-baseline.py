#!/usr/bin/env python3
"""시험 DB의 초기 상태와 잠금 대기를 읽기 전용으로 수집한다. 업무 데이터를 변경하지 않는다."""

import json
import subprocess
import sys
import time
from pathlib import Path

PROJECT = Path(__file__).resolve().parent.parent


def query(sql):
    """컨테이너 내부 계정으로 고정 시험 DB에 접속해 단일 JSON 결과를 받는다."""
    result = subprocess.run(
        ['docker', 'compose', 'exec', '-T', 'postgres', 'sh', '-c',
         'exec psql -X -U "$POSTGRES_USER" -d seat_load_test -At -v ON_ERROR_STOP=1'],
        input=sql, text=True, capture_output=True, cwd=PROJECT, timeout=15, check=True)
    return json.loads(result.stdout.strip())


def snapshot(performance_id):
    """초기 가용성·앱 연결 대상·기존 선점 이력을 기록해 잘못된 기준선을 막는다."""
    return query(f"""
SELECT json_build_object(
 'observed_at', clock_timestamp(), 'database', current_database(),
 'performance_id', {performance_id},
 'name', (SELECT name FROM performance WHERE id={performance_id}),
 'total', (SELECT count(*) FROM performance_seat WHERE performance_id={performance_id}),
 'available', (SELECT count(*) FROM performance_seat WHERE performance_id={performance_id}
               AND status='AVAILABLE' AND current_hold_id IS NULL),
 'history', (SELECT count(*) FROM hold_seat h JOIN performance_seat s ON s.id=h.performance_seat_id
             WHERE s.performance_id={performance_id}),
 'request_history', (SELECT count(*) FROM hold_request
                     WHERE request_payload->>'performanceId'='{performance_id}'),
 'app_connections', (SELECT count(*) FROM pg_stat_activity
                     WHERE application_name='seat-load-test' AND datname=current_database()),
 'wrong_db_connections', (SELECT count(*) FROM pg_stat_activity
                          WHERE application_name='seat-load-test' AND datname<>current_database())
);
""")


def observe(directory):
    """종료 파일이 생길 때까지 약 1초 간격으로 세션과 차단 관계를 저장한다."""
    sql = """
SELECT json_build_object('observed_at', clock_timestamp(),
 'sessions', COALESCE((SELECT json_agg(row_to_json(s)) FROM (
   SELECT pid, application_name, state, wait_event_type, wait_event,
          pg_blocking_pids(pid) AS blocking_pids,
          CASE WHEN state='active' THEN clock_timestamp()-query_start END AS query_age
   FROM pg_stat_activity WHERE datname=current_database()
     AND backend_type='client backend' AND pid<>pg_backend_pid() ORDER BY pid
 ) s), '[]'::json));
"""
    with (directory / 'db-waits.jsonl').open('a', encoding='utf-8') as output:
        while not (directory / 'observer.stop').exists():
            started = time.monotonic()
            try:
                output.write(json.dumps(query(sql), ensure_ascii=False) + '\n')
                output.flush()
                (directory / 'observer.ready').touch()
            except Exception as error:
                (directory / 'observer.error').write_text(str(error), encoding='utf-8')
                raise
            while time.monotonic() - started < 1:
                if (directory / 'observer.stop').exists():
                    return
                time.sleep(0.1)


def main():
    """사전 검사·주기 관측·종료 시점 스냅샷 중 지정한 작업만 수행한다."""
    mode, output, raw_id = sys.argv[1:]
    performance_id = int(raw_id)
    if performance_id <= 0:
        raise ValueError('공연 ID는 양수여야 합니다.')
    directory = Path(output)
    if mode == 'observe':
        observe(directory)
        return
    if mode not in ('preflight', 'after'):
        raise ValueError('알 수 없는 실행 모드')
    data = snapshot(performance_id)
    (directory / f'db-{mode}.json').write_text(
        json.dumps(data, ensure_ascii=False, indent=2), encoding='utf-8')
    if mode == 'preflight':
        valid = (data['database'] == 'seat_load_test' and data['name'] == 'LOAD-BASELINE-01'
                 and data['total'] == data['available'] == 1000 and data['history'] == 0
                 and data['request_history'] == 0
                 and data['app_connections'] > 0 and data['wrong_db_connections'] == 0)
        if not valid:
            raise SystemExit('사전 검사 실패. db-preflight.json을 확인하세요. 부하를 시작하지 않습니다.')
        print('사전 검사 통과: 시험 DB 앱 연결, 미사용 본 측정 공연 1,000석 확인')


if __name__ == '__main__':
    main()
