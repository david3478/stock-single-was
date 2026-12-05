package com.example.stocksinglewas.global.measure;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import com.example.stocksinglewas.global.config.MeasureProperties;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

class OrderArrivalFilterTest {

    private static final long BASE_EPOCH_US = 1_800_000_000_000_000L;

    private final AtomicLong nanos = new AtomicLong();
    private SimpleMeterRegistry meters;
    private OrderStageRecorder recorder;
    private OrderArrivalFilter filter;

    @BeforeEach
    void setUp() {
        meters = new SimpleMeterRegistry();
        recorder = new OrderStageRecorder(meters, new MeasureProperties(true, 10), nanos::get, () -> BASE_EPOCH_US);
        filter = new OrderArrivalFilter(recorder);
        nanos.set(50_000_000); // 기록기 생성 50ms 뒤 도착
    }

    /** 컨트롤러 대신: 종목 조회 2ms 뒤 주문 7을 저장한다. */
    private final HttpServlet orderController = new HttpServlet() {
        @Override
        protected void service(HttpServletRequest req, HttpServletResponse resp) {
            recorder.time(Stage.A2, () -> nanos.addAndGet(2_000_000));
            recorder.bindOrder(7, 10, "c-7", "AAA");
        }
    };

    private MockHttpServletRequest request(String method, String uri) {
        MockHttpServletRequest req = new MockHttpServletRequest(method, uri);
        req.setRequestURI(uri);
        return req;
    }

    private long count(Stage stage) {
        return meters.get("order.stage").tag("stage", stage.name()).timer().count();
    }

    @Test
    void 주문_접수_요청의_구간을_기록하고_앞단_대기를_잰다() throws Exception {
        MockHttpServletRequest req = request("POST", "/api/accounts/10/orders");
        req.addHeader(OrderArrivalFilter.CLIENT_SENT_HEADER, Long.toString((BASE_EPOCH_US + 50_000) / 1000 - 30));

        filter.doFilter(req, new MockHttpServletResponse(), new MockFilterChain(orderController));

        assertThat(count(Stage.A2)).isEqualTo(1);
        assertThat(meters.get("order.stage").tag("stage", "A0").timer().totalTime(TimeUnit.MILLISECONDS)).isEqualTo(30.0);
    }

    @Test
    void 요청이_끝나면_작업을_닫는다() throws Exception {
        filter.doFilter(request("POST", "/api/accounts/10/orders"), new MockHttpServletResponse(),
                new MockFilterChain(orderController));

        // 작업 밖이므로 기록되지 않는다
        recorder.time(Stage.A2, () -> nanos.addAndGet(1));
        assertThat(count(Stage.A2)).isEqualTo(1);
    }

    @Test
    void 주문_접수가_아닌_요청은_재지_않는다() throws Exception {
        filter.doFilter(request("GET", "/api/accounts/10/orders"), new MockHttpServletResponse(),
                new MockFilterChain(orderController));

        assertThat(count(Stage.A2)).isZero();
    }

    @Test
    void 보낸_시각_헤더가_숫자가_아니면_앞단_대기만_빼고_잰다() throws Exception {
        MockHttpServletRequest req = request("POST", "/api/accounts/10/orders");
        req.addHeader(OrderArrivalFilter.CLIENT_SENT_HEADER, "not-a-number");

        filter.doFilter(req, new MockHttpServletResponse(), new MockFilterChain(orderController));

        assertThat(count(Stage.A0)).isZero();
        assertThat(count(Stage.A2)).isEqualTo(1);
    }
}
