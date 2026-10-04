// 만료 전 승인과 같은 이벤트 재전송은 최초 확정 결과를 반환해야 한다.
export function validPaymentApproval(status, body, item) {
  return status===200 && body!==null && body.eventId===item.event.eventId
    && body.processingResult==='HOLD_CONFIRMED' && body.reasonCode===null;
}
