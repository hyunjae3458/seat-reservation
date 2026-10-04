package org.example.seatreservation.payment.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/** 결제 정책 속성의 외부 설정 바인딩을 등록한다. */
@Configuration
@EnableConfigurationProperties(PaymentProperties.class)
public class PaymentConfiguration {}
