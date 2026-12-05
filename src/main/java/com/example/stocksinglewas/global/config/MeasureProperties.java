package com.example.stocksinglewas.global.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.Positive;

/**
 * 측정설정(ADR 0017). application.yaml의 trading.measure 값.
 * 구간 히스토그램은 항상 기록한다. 이 설정은 측정할 때만 켜는 것을 정한다.
 *
 * @param enabled       켜면 클라이언트가 보낸 시각 헤더로 앞단 대기(A0)를 재고, 주문별 구간 시각을 메모리에 모은다
 * @param traceCapacity 주문별 기록 상한. 넘으면 더 모으지 않고 넘은 건수를 센다
 */
@Validated
@ConfigurationProperties("trading.measure")
public record MeasureProperties(boolean enabled, @Positive int traceCapacity) {
}
