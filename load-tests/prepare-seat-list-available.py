#!/usr/bin/env python3
"""고정 시험 DB에 조회 전용 공연을 추가한다. 기존 데이터는 변경/초기화하지 않는다."""
import json
import subprocess
from pathlib import Path


def main():
    """같은 준비 명령의 반복은 기존 공연을 재사용하고 실제 ID/좌석 수를 출력한다."""
    sql = """
BEGIN;
SELECT pg_advisory_xact_lock(20261004, 3001) \g /dev/null
DO $$
DECLARE target_id bigint;
BEGIN
 IF current_database() <> 'seat_load_test' THEN
   RAISE EXCEPTION 'seat_load_test만 허용합니다';
 END IF;
 IF (SELECT count(*) FROM performance WHERE name='LOAD-SEAT-LIST-AVAILABLE') > 1 THEN
   RAISE EXCEPTION '같은 이름의 공연이 여러 개 있습니다';
 END IF;
 SELECT id INTO target_id FROM performance WHERE name='LOAD-SEAT-LIST-AVAILABLE';
 IF target_id IS NULL THEN
   INSERT INTO performance(name) VALUES ('LOAD-SEAT-LIST-AVAILABLE') RETURNING id INTO target_id;
   INSERT INTO performance_seat(performance_id, seat_number, status)
   SELECT target_id, 'S' || lpad(n::text, 4, '0'), 'AVAILABLE' FROM generate_series(1,1000) n;
 END IF;
 IF (SELECT count(*) FROM performance_seat WHERE performance_id=target_id) <> 1000
 OR EXISTS (SELECT 1 FROM performance_seat WHERE performance_id=target_id
            AND (status<>'AVAILABLE' OR current_hold_id IS NOT NULL))
 OR EXISTS (SELECT 1 FROM hold_seat h JOIN performance_seat s ON s.id=h.performance_seat_id
            WHERE s.performance_id=target_id)
 OR EXISTS (SELECT 1 FROM hold_request WHERE request_payload->>'performanceId'=target_id::text) THEN
   RAISE EXCEPTION '기존 조회용 데이터가 기준선 조건과 다릅니다. 자동 초기화하지 않습니다';
 END IF;
END $$;
COMMIT;
SELECT json_build_object('performanceId',p.id,'name',p.name,'seats',count(s.id))
FROM performance p JOIN performance_seat s ON s.performance_id=p.id
WHERE p.name='LOAD-SEAT-LIST-AVAILABLE' GROUP BY p.id,p.name;
"""
    result = subprocess.run(
        ['docker', 'compose', 'exec', '-T', 'postgres', 'sh', '-c',
         'exec psql -X -q -U "$POSTGRES_USER" -d seat_load_test -At -v ON_ERROR_STOP=1'],
        input=sql, text=True, capture_output=True,
        cwd=Path(__file__).resolve().parent.parent, timeout=30)
    if result.returncode:
        raise SystemExit(result.stderr)
    print(json.dumps(json.loads(result.stdout.strip()), ensure_ascii=False, indent=2))


if __name__ == '__main__':
    main()
