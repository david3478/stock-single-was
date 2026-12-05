package com.example.stocksinglewas.global.measure;

import java.io.IOException;
import java.util.regex.Pattern;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 주문 접수 요청 하나를 구간기록기의 작업으로 연다(ADR 0017). 가장 먼저 실행해 "앱 진입" 시각을 잡는다.
 * 측정 설정이 켜져 있으면 클라이언트가 보낸 시각 헤더(epoch ms)로 앞단 대기(A0)를 잰다.
 * 진입 전 대기(Nginx·Tomcat 앞 줄)는 앱 안에서는 보이지 않으므로 다른 서버의 시계를 쓴다.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class OrderArrivalFilter extends OncePerRequestFilter {

    public static final String CLIENT_SENT_HEADER = "X-Client-Sent-Ms";
    private static final Pattern PLACE_ORDER = Pattern.compile("^/api/accounts/\\d+/orders$");

    private final OrderStageRecorder recorder;

    public OrderArrivalFilter(OrderStageRecorder recorder) {
        this.recorder = recorder;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equals(request.getMethod()) || !PLACE_ORDER.matcher(request.getRequestURI()).matches();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long arrival = recorder.now();
        recorder.beginWork(Stage.A1);
        try {
            String sent = request.getHeader(CLIENT_SENT_HEADER);
            if (sent != null) {
                try {
                    recorder.frontWait(Long.parseLong(sent.trim()), arrival);
                } catch (NumberFormatException ignored) {
                    // 측정 도구가 아닌 클라이언트의 값이다. 앞단 대기만 빼고 잰다
                }
            }
            chain.doFilter(request, response);
        } finally {
            recorder.flushRequest();
        }
    }
}
