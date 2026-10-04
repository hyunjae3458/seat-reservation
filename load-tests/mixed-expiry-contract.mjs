// 결과 순서에 따라 허용된 두 경합 결과 또는 정책별 단일 결과만 인정한다.
export function validMixedCase(c, r) {
  const event=(i,result,reason=null)=>r[i]?.status===200 && r[i]?.body?.processingResult===result && r[i]?.body?.reasonCode===reason && r[i]?.body?.eventId===c.events[r[i].eventKey]?.eventId;
  const unavailable=i=>r[i]?.status===409&&r[i]?.body?.code==='SEAT_UNAVAILABLE';
  if(c.group==='user-cancel-vs-approve') return r.length===2 && ((event(0,'HOLD_CONFIRMED')&&r[1].status===409&&r[1].body?.code==='HOLD_ALREADY_CONFIRMED')||(event(0,'FOLLOW_UP_REQUIRED','USER_CANCELLED')&&r[1].status===204));
  if(c.group==='provider-cancel-vs-approve') return r.length===2 && event(1,'PAYMENT_CANCELLED')&&(event(0,'HOLD_CONFIRMED')||event(0,'NO_CHANGE','ALREADY_CANCELLED'));
  if(c.group==='reclaim-vs-approve') {
    const b=r[1]?.body;
    const held=r[1]?.status===201 && Number.isSafeInteger(b?.holdId)&&b.holdId>0&&b.status==='HELD'&&b.performanceId===c.payload.performanceId&&Array.isArray(b.seatIds)&&JSON.stringify([...b.seatIds].sort((a,b)=>a-b))===JSON.stringify(c.payload.seatIds);
    return r.length===2&&((event(0,'HOLD_CONFIRMED','LATE_CONFIRMATION')&&unavailable(1))||(event(0,'FOLLOW_UP_REQUIRED','SEAT_UNAVAILABLE')&&held));
  }
  if(c.group==='late-available') return r.length===1&&event(0,'HOLD_CONFIRMED','LATE_CONFIRMATION');
  if(c.group==='window-exceeded') return r.length===1&&event(0,'FOLLOW_UP_REQUIRED','LATE_APPROVAL_WINDOW_EXCEEDED');
  if(c.group==='user-cancelled') return r.length===1&&event(0,'FOLLOW_UP_REQUIRED','USER_CANCELLED');
  if(c.group==='partial-occupied') return r.length===2&&event(0,'FOLLOW_UP_REQUIRED','SEAT_UNAVAILABLE')&&event(1,'PAYMENT_CANCELLED');
  if(c.group==='refund-sticky') return r.length===4&&event(0,'FOLLOW_UP_REQUIRED','SEAT_UNAVAILABLE')&&r[1].status===204&&event(2,'NO_CHANGE','ALREADY_APPROVED')&&event(3,'PAYMENT_CANCELLED');
  return false;
}
