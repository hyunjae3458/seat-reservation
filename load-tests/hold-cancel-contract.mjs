// 本문 없는204의 k6 표현(null 또는 빈 문자열)만 정상 취소 응답으로 인정한다.
export function validCancellation(status, body) {
  return status===204 && (body===null || body==='');
}
