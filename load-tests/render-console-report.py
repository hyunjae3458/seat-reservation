#!/usr/bin/env python3
"""k6 콘솔 결과를 독립적인 요약 HTML로 보존한다. 내장 시계열 보고서와 구분한다."""

import html
import re
import sys
from pathlib import Path


def render_report(log_path: Path, output_path: Path) -> None:
    """실제 로그의 지표와 체크만 표시하며 시계열이나 미확인 성공 결과를 만들지 않는다."""
    raw = log_path.read_text(encoding="utf-8")
    text = re.sub(r"\x1b\[[0-?]*[ -/]*[@-~]", "", raw)
    total = text.split("TOTAL RESULTS", 1)[-1] if "TOTAL RESULTS" in text else ""
    metrics = dict(re.findall(r"^\s*([a-z][a-z0-9_]+)\.{2,}:\s*(.+)$", total, re.M))
    checks = re.findall(r"^\s*([✓✗✘])\s+(.+)$", total, re.M)
    titles = {
        "checks_total": "검증 조건 수",
        "checks_succeeded": "검증 성공",
        "checks_failed": "검증 실패",
        "http_reqs": "HTTP 요청 수",
        "http_req_failed": "예상 밖 HTTP 실패",
        "http_req_duration": "HTTP 응답시간",
        "iteration_duration": "시나리오 전체 시간",
        "iterations": "시나리오 실행 횟수",
        "data_received": "수신 데이터",
        "data_sent": "송신 데이터",
        "seat_list_completed": "완료된 목록 조회 요청",
        "seat_list_success_count": "정상 목록 응답 건수",
        "seat_list_technical_failure": "목록 조회 기술 실패율",
        "seat_list_invalid_response": "목록 조회 응답 계약 위반율",
        "seat_list_duration": "목록 GET 응답시간",
        "mixed_completed": "완료된 경합·만료 케이스",
        "mixed_invalid": "경합 결과·정책 오류율",
        "mixed_technical_failure": "기술 오류 발생 케이스율",
        "provider_cancel_completed": "완료된 제공자 취소·역순 이벤트",
        "provider_cancel_technical_failure": "제공자 이벤트 기술 실패율",
        "provider_cancel_invalid_response": "제공자 이벤트 계약 오류율",
        "provider_cancel_duration": "제공자 이벤트 응답시간",
        "payment_approval_completed": "완료된 승인 이벤트",
        "payment_approval_technical_failure": "승인 기술 실패율",
        "payment_approval_invalid_response": "승인 계약 오류율",
        "payment_approval_duration": "승인 응답시간",
        "payment_preparation_completed": "완료된 결제 준비 요청",
        "payment_preparation_technical_failure": "결제 준비 기술 실패율",
        "payment_preparation_invalid_response": "결제 준비 계약 오류율",
        "payment_preparation_duration": "결제 준비 응답시간",
        "cancel_completed": "완료된 취소 요청",
        "cancel_technical_failure": "취소 기술 실패율",
        "cancel_invalid_response": "취소 응답 계약 위반율",
        "cancel_duration": "취소 응답시간",
        "replay_completed": "완료된 재전송 요청",
        "replay_correct_count": "기존 결과 보존 건수",
        "replay_technical_failure": "재전송 기술 실패율",
        "replay_invalid_response": "재전송 응답 계약 위반율",
        "replay_duration": "재전송 응답시간",
        "hold_completed": "완료된 선점 요청",
        "hold_created_count": "신규 선점 성공 건수",
        "hold_rejected_count": "정상 좌석 경쟁 거절 건수",
        "hold_temporary_error_count": "일시 오류 건수",
        "hold_server_error_count": "서버 오류 건수",
        "hold_transport_error_count": "통신 오류 건수",
        "hold_unexpected_count": "예상 밖 응답 건수",
        "hold_technical_failure": "기술 오류·예상 밖 결과 비율",
        "hold_duration": "선점 POST 응답시간",
        "hold_created_duration": "신규 성공 응답시간",
        "hold_rejected_duration": "정상 거절 응답시간",
    }
    rows = "".join(
        f"<tr><th>{html.escape(titles.get(key, key))}</th>"
        f"<td>{html.escape(value)}</td></tr>" for key, value in metrics.items()
    )
    check_rows = "".join(
        f'<li class="{"pass" if symbol == "✓" else "fail"}">'
        f"{html.escape(symbol)} {html.escape(description)}</li>"
        for symbol, description in checks
    )
    warning = "" if metrics else "<p>완료 요약이 없습니다. 아래 원본 로그에서 오류를 확인하세요.</p>"
    document = """<!doctype html>
<html lang="ko"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>k6 API 시험 결과</title>
<style>
body{margin:0;background:#f3f5f8;color:#182334;font:16px/1.65 system-ui,sans-serif}
main{max-width:1000px;margin:40px auto;padding:0 24px}
h1{margin-bottom:8px}h2{font-size:21px}p{color:#4b586c}
section{background:white;border:1px solid #dde3ed;border-radius:12px;padding:24px;margin:20px 0}
table{width:100%;border-collapse:collapse}th,td{text-align:left;padding:12px;border-bottom:1px solid #e6eaf0}
th{width:26%}td{overflow-wrap:anywhere;font-variant-numeric:tabular-nums}
ul{list-style:none;padding:0}.pass{color:#17683c}.fail{color:#a32929}
pre{background:#142033;color:#eef3fa;padding:18px;overflow:auto;border-radius:8px;font-size:13px}
@media(max-width:600px){main{padding:0 12px}section{padding:14px}th,td{padding:8px}}
</style></head><body><main><h1>k6 API 시험 결과</h1>
<p>저장된 콘솔 로그를 바탕으로 만든 요약 보고서입니다. k6 내장 시계열 보고서와는 다릅니다.</p>
<p>전체 HTTP 지표에는 준비 조회가 포함될 수 있습니다. 선점은 hold, 목록 조회는 seat_list, 재전송은 replay 지표의 건수·응답시간을 확인하세요. 소규모 확인 실행의 수치를 부하 성능으로 해석하지 마세요.</p>
"""
    document += f"<p>원본: {html.escape(log_path.parent.name)}/console.log</p>{warning}"
    document += f"<section><h2>검증 결과</h2><ul>{check_rows}</ul></section>"
    document += f"<section><h2>실행 지표</h2><table>{rows}</table>"
    document += "<p>avg: 평균 · med: 중앙값 · max: 최대 · p(95): 95백분위. 각 결과의 표본 수를 함께 확인하세요.</p></section>"
    document += f"<section><details><summary>원본 콘솔 로그</summary><pre>{html.escape(text)}</pre></details></section>"
    document += "</main></body></html>"
    output_path.write_text(document, encoding="utf-8")


if __name__ == "__main__":
    if len(sys.argv) != 3:
        raise SystemExit("사용법: python3 render-console-report.py console.log report.html")
    render_report(Path(sys.argv[1]), Path(sys.argv[2]))
