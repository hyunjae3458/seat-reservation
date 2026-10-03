package org.example.seatreservation.hold.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** 선점 유지 시간과 잠금 대기 시간의 설정 바인딩을 등록한다. */
@Configuration
@EnableConfigurationProperties(HoldProperties.class)
public class HoldConfiguration {}
