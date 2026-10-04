// 최초 준비의 유효 식별자와 반복 준비의 기존 결제 ID·상태 보존을 검사한다.
export function validPaymentPreparation(status, body, item, mode) {
  return status===200 && body!==null && Number.isSafeInteger(body.paymentId) && body.paymentId>0
    && body.holdId===item.response.holdId && body.status==='PENDING'
    && (mode==='first' || body.paymentId===item.payment.paymentId);
}
