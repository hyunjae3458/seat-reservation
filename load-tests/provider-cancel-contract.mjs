// 취소는 완료 결과, 취소 후 늦은 승인은 상태 불변과 취소 유지 사유를 반환한다.
export function validProviderCancel(status, body, item, mode) {
  return status===200 && body!==null && body.eventId===item.event.eventId
    && body.processingResult===(mode==='late'?'NO_CHANGE':'PAYMENT_CANCELLED')
    && body.reasonCode===(mode==='late'?'ALREADY_CANCELLED':null);
}
