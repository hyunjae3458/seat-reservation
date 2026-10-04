#!/usr/bin/env python3
"""보존된 혼합 경합·만료 정책 시험 원본에서 수치와 검사 결과를 재계산한다."""
import sys
import importlib.util
import collections
import datetime
import json
import re
from pathlib import Path

ROOT = Path(sys.argv[1]).resolve()
spec = importlib.util.spec_from_file_location('cancel', Path(__file__).with_name('prepare-mixed-expiry.py'))
cancel = importlib.util.module_from_spec(spec)
spec.loader.exec_module(cancel)


def seconds(value):
    """ISO 시각의 소수 정밀도를 Python3.9 호환으로 맞춘다."""
    value = re.sub(r'\.(\d+)(?=Z|[+-]\d\d:)', lambda m: '.' + m[1][:6].ljust(6, '0'), value)
    return datetime.datetime.fromisoformat(value.replace('Z', '+00:00')).timestamp()


def stats(values):
    """k6와 같은 선형 백분위 방식으로 실제 표본을 요약한다."""
    ordered = sorted(values)
    def percentile(q):
        """인접 표본 사이를 선형 보간한다."""
        index = (len(ordered) - 1) * q
        low = int(index)
        return ordered[low] + (ordered[min(low + 1, len(ordered)-1)] - ordered[low]) * (index-low)
    return {'count': len(values), 'avg': sum(values)/len(values), 'min': min(values),
            'max': max(values), 'p95': percentile(.95), 'p99': percentile(.99)}


def main():
    """HTTP·반복 시간과 DB/Prometheus 관측을 함께 출력하고 증거 JSON으로 저장한다."""
    fixture = json.loads((ROOT/'fixture.json').read_text())
    total = 400
    requests = []
    for line in (ROOT/'requests.log').read_text().splitlines():
        match = re.search(r' msg=(".*")$', line)
        if match:
            item = json.loads(json.loads(match[1]))
            if item.get('kind') == 'result':
                requests.append(item)
    k6 = collections.defaultdict(list)
    for line in (ROOT/'metrics.json').read_text().splitlines():
        item = json.loads(line)
        if item.get('type') == 'Point':
            k6[item['metric']].append(item['data'])
    prom = json.loads((ROOT/'prometheus-observed.json').read_text())
    series = prom['metrics']['data']['result']
    # 준비 요청을 제외하도록 실행 직전의 안정된 카운터부터 비교한다.
    measurement_start = int((ROOT/'measurement-start.txt').read_text())
    for item in series:
        item['values'] = [v for v in item['values'] if v[0] >= measurement_start]
    def select(name):
        """지정 지표의 모든 시계열을 반환한다."""
        return [s for s in series if s['metric']['__name__'] == name]
    def delta(name):
        """카운터 감소를 검사한 뒤 증가량을 합산한다."""
        total = 0
        for s in select(name):
            values = [float(v) for _,v in s['values']]
            assert all(b >= a for a,b in zip(values,values[1:])), name
            total += values[-1]-values[0]
        return total
    def peak(name):
        """게이지의 관측 최댓값을 구한다."""
        return max(float(v) for s in select(name) for _,v in s['values'])
    heaps = collections.defaultdict(float)
    for s in select('jvm_memory_used_bytes'):
        if s['metric'].get('area') == 'heap':
            for t,v in s['values']:
                heaps[t] += float(v)
    before = json.loads((ROOT/'db-before.json').read_text())
    after = json.loads((ROOT/'db-after.json').read_text())
    cancel.verify(ROOT, fixture, before, after)
    start = min(seconds(r['startedAt']) for r in requests)
    end = max(seconds(r['finishedAt']) for r in requests)
    samples = [json.loads(s) for s in (ROOT/'db-waits.jsonl').read_text().splitlines()]
    result = {
      'scenario':ROOT.name,'performance_id':json.loads((ROOT/'fixture.json').read_text())['performanceId'],
      'runner_exit_code':int((ROOT/'runner-exit-code.txt').read_text()),'observer_error':(ROOT/'observer.error').read_text() if (ROOT/'observer.error').exists() else None,
      'cases':len(requests),'requests':sum(len(r['responses']) for r in requests),'unique_indices':len({r['index'] for r in requests}),
      'all_indices_present':{r['index'] for r in requests}==set(range(total)),
      'outcomes':json.loads((ROOT/'verification.json').read_text())['outcomes'],
      'http_statuses':dict(collections.Counter(x['status'] for r in requests for x in r['responses'])),
      'start_epoch':start,'end_epoch':end,'request_window_seconds':end-start,
      'http_request_window_rps':sum(len(r['responses']) for r in requests)/(end-start),
      'duration_ms':stats([x['durationMs'] for r in requests for x in r['responses']]),
      'iteration_ms':stats([p['value'] for p in k6['iteration_duration']]),
      'received_bytes_including_setup':sum(p['value'] for p in k6['data_received']),
      'http_reqs_including_setup':sum(p['value'] for p in k6['http_reqs']),
      'db_seats_identical':before['seats']==after['seats'],
      'db_all_identical':before==after,
      'db_contract_passed':True,
      'requests_per_case':dict(collections.Counter(r['group'] for r in requests)),
      'prometheus':{
        'range_start':measurement_start,'range_end':prom['end'],
        'scrape_up_min':min(float(v) for s in select('up') for _,v in s['values']),
        'connections_active_max':peak('hikaricp_connections_active'),
        'pending_max':peak('hikaricp_connections_pending'),
        'acquire_count':delta('hikaricp_connections_acquire_seconds_count'),
        'acquire_avg_ms':1000*delta('hikaricp_connections_acquire_seconds_sum')/delta('hikaricp_connections_acquire_seconds_count'),
        'usage_count':delta('hikaricp_connections_usage_seconds_count'),
        'usage_avg_ms':1000*delta('hikaricp_connections_usage_seconds_sum')/delta('hikaricp_connections_usage_seconds_count'),
        'timeout_increase':delta('hikaricp_connections_timeout_total'),
        'process_cpu_max_percent':100*peak('process_cpu_usage'),
        'system_cpu_max_percent':100*peak('system_cpu_usage'),
        'heap_min_mib':min(heaps.values())/2**20,'heap_max_mib':max(heaps.values())/2**20,
        'gc_pause_count':delta('jvm_gc_pause_seconds_count'),
        'gc_pause_total_ms':1000*delta('jvm_gc_pause_seconds_sum'),
      },
      'db_observation':{'samples':len(samples),'last_sample':samples[-1]['observed_at'],
         'samples_with_blockers':sum(any(s['blocking_pids'] for s in x['sessions']) for x in samples)},
    }
    (ROOT/'verified-analysis.json').write_text(json.dumps(result,ensure_ascii=False,indent=2))
    compact = {k:v for k,v in result.items() if k!='requests_per_case'}
    print(json.dumps(compact,ensure_ascii=False,indent=2))


if __name__ == '__main__':
    main()
