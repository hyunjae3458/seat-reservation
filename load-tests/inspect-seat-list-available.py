#!/usr/bin/env python3
"""조회 시험의 고정 데이터와 앱 연결을 검사하고 전후 DB 상태를 대조한다."""
import importlib.util
import json
import sys
from pathlib import Path

spec = importlib.util.spec_from_file_location('baseline_observer', Path(__file__).with_name('observe-baseline.py'))
observer = importlib.util.module_from_spec(spec)
spec.loader.exec_module(observer)


def main():
    """조회용 공연만 허용하며 준비/종료 시점 스냅샷을 보존한다."""
    mode, output, raw_id = sys.argv[1:]
    if mode not in ('preflight', 'after'):
        raise SystemExit('preflight 또는 after를 지정하세요.')
    performance_id = int(raw_id)
    if performance_id <= 0:
        raise SystemExit('공연 ID는 양수여야 합니다.')
    directory = Path(output)
    data = observer.snapshot(performance_id)
    data['seats'] = observer.query(f"""
SELECT COALESCE(json_agg(s ORDER BY s."seatId"), '[]'::json) FROM (
 SELECT id AS "seatId", seat_number AS "seatNumber", status,
        current_hold_id AS "currentHoldId"
 FROM performance_seat WHERE performance_id={performance_id}
) s;
""")
    (directory / f'db-{mode}.json').write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding='utf-8')
    valid = (data['database'] == 'seat_load_test'
             and data['name'] == 'LOAD-SEAT-LIST-AVAILABLE'
             and data['total'] == data['available'] == len(data['seats']) == 1000
             and data['history'] == data['request_history'] == 0
             and data['app_connections'] > 0 and data['wrong_db_connections'] == 0
             and all(s['status'] == 'AVAILABLE' and s['currentHoldId'] is None for s in data['seats']))
    if not valid:
        raise SystemExit('조회 시험 데이터/연결 검사 실패. DB 스냅샷을 확인하세요.')
    if mode == 'after':
        before = json.loads((directory / 'db-preflight.json').read_text(encoding='utf-8'))
        if data['seats'] != before['seats']:
            raise SystemExit('조회 전후 좌석 상태가 다릅니다.')
    print('검사 통과: 시험 DB, 조회용 가용 1000석, 선점 이력 없음' if mode == 'preflight'
          else '전후 비교 통과: 좌석 데이터 동일, 대상 선점/요청 이력 없음')


if __name__ == '__main__':
    main()
