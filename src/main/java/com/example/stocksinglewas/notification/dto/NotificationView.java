package com.example.stocksinglewas.notification.dto;

/**
 * 브라우저로 보내는 알림 하나.
 *
 * @param id      알림 번호. SSE 이벤트 id이며 브라우저가 재연결할 때 Last-Event-ID로 돌려준다
 * @param orderId 알림 대상 주문번호. 브라우저로는 보내지 않는다(payload에 같은 값이 있다). 구간 측정이 주문을 찾는 데 쓴다(ADR 0017)
 * @param type    알림종류. SSE 이벤트 이름
 * @param payload 주문 결과 JSON
 */
public record NotificationView(long id, long orderId, String type, String payload) {
}
