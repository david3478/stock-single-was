package com.example.stocksinglewas.global.measure;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.example.stocksinglewas.global.config.MeasureProperties;

import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

class OrderStageRecorderTest {

    private static final long MS = 1_000_000L;
    /** 기록기가 만들어질 때의 벽시계(epoch μs). 나노 시계 0과 같은 순간이다. */
    private static final long BASE_EPOCH_US = 1_800_000_000_000_000L;

    private final AtomicLong nanos = new AtomicLong();
    private SimpleMeterRegistry meters;
    private OrderStageRecorder recorder;

    @BeforeEach
    void setUp() {
        recorder = newRecorder(true, 100);
    }

    private OrderStageRecorder newRecorder(boolean enabled, int capacity) {
        nanos.set(0);
        meters = new SimpleMeterRegistry();
        return new OrderStageRecorder(meters, new MeasureProperties(enabled, capacity), nanos::get, () -> BASE_EPOCH_US);
    }

    private void advance(long ms) {
        nanos.addAndGet(ms * MS);
    }

    private Timer timer(Stage stage) {
        return meters.get("order.stage").tag("stage", stage.name()).timer();
    }

    private double ms(Stage stage) {
        return timer(stage).totalTime(TimeUnit.MILLISECONDS);
    }

    /** 접수 하나: 종목 조회 → 중복 조회 → 예약 → INSERT → 커밋. 주문번호를 묶고 끝낸다. */
    private void acceptOrder(long orderId, long accountId) {
        recorder.beginWork(Stage.A1);
        recorder.time(Stage.A2, () -> advance(1));
        recorder.time(Stage.A3, () -> advance(1));
        recorder.time(Stage.A4, () -> advance(1));
        recorder.time(Stage.A5, () -> advance(1));
        advance(2);
        recorder.commitSince(Stage.A6, Stage.A5);
        recorder.bindOrder(orderId, accountId, "c-" + orderId, "AAA");
        recorder.enqueued(orderId);
        recorder.flushRequest();
    }

    private List<String> rowsOf(long orderId) {
        return recorder.exportCsv().lines().filter(l -> l.startsWith(orderId + ",")).toList();
    }

    @Test
    void 구간을_재면_그_구간_히스토그램에_기록한다() {
        recorder.beginWork(Stage.A1);
        recorder.time(Stage.A2, () -> advance(5));
        recorder.bindOrder(1, 10, "c-1", "AAA");
        recorder.flushRequest();

        assertThat(timer(Stage.A2).count()).isEqualTo(1);
        assertThat(ms(Stage.A2)).isEqualTo(5.0);
    }

    @Test
    void 주문에_묶이지_않은_요청은_기록하지_않는다() {
        recorder.beginWork(Stage.A1);
        recorder.time(Stage.A2, () -> advance(5));
        recorder.flushRequest();

        assertThat(timer(Stage.A2).count()).isZero();
        assertThat(recorder.exportCsv().lines().count()).isEqualTo(1); // 머리글만
    }

    @Test
    void 커넥션_대기는_구간_시간에서_빼고_A1에_합쳐_기록한다() {
        recorder.beginWork(Stage.A1);
        recorder.time(Stage.A2, () -> {
            long s = nanos.get();
            advance(2);
            recorder.connectionAcquired(s, nanos.get());
            advance(3);
        });
        recorder.time(Stage.A3, () -> {
            long s = nanos.get();
            advance(4);
            recorder.connectionAcquired(s, nanos.get());
            advance(1);
        });
        recorder.bindOrder(1, 10, "c-1", "AAA");
        recorder.flushRequest();

        assertThat(ms(Stage.A2)).isEqualTo(3.0);
        assertThat(ms(Stage.A3)).isEqualTo(1.0);
        assertThat(timer(Stage.A1).count()).isEqualTo(1);
        assertThat(ms(Stage.A1)).isEqualTo(6.0);
    }

    @Test
    void 측정을_켜면_주문별_구간_시작과_끝을_CSV로_내보낸다() {
        recorder.beginWork(Stage.A1);
        advance(1);
        recorder.time(Stage.A2, () -> advance(5));
        recorder.bindOrder(7, 10, "c-7", "AAA");
        recorder.flushRequest();

        assertThat(recorder.exportCsv().lines().findFirst().orElseThrow())
                .isEqualTo("order_id,account_id,client_order_id,symbol,batch_size,stage,start_us,end_us,net_us");
        assertThat(rowsOf(7)).containsExactly(
                "7,10,c-7,AAA,0,A2," + (BASE_EPOCH_US + 1_000) + "," + (BASE_EPOCH_US + 6_000) + ",5000");
    }

    @Test
    void 커넥션_대기가_안에_있는_구간은_시작과_끝을_그대로_쓰고_net에서_뺀다() {
        recorder.beginWork(Stage.A1);
        recorder.time(Stage.A3, () -> {
            advance(1); // SQL 준비
            long s = nanos.get();
            advance(2);
            recorder.connectionAcquired(s, nanos.get());
            advance(3);
        });
        recorder.bindOrder(7, 10, "c-7", "AAA");
        recorder.flushRequest();

        assertThat(rowsOf(7)).containsExactly(
                "7,10,c-7,AAA,0,A3," + BASE_EPOCH_US + "," + (BASE_EPOCH_US + 6_000) + ",4000",
                "7,10,c-7,AAA,0,A1," + (BASE_EPOCH_US + 1_000) + "," + (BASE_EPOCH_US + 3_000) + ",2000");
        assertThat(ms(Stage.A3)).isEqualTo(4.0);
    }

    @Test
    void 측정을_끄면_주문별_기록은_남기지_않고_히스토그램은_남긴다() {
        recorder = newRecorder(false, 100);
        acceptOrder(1, 10);

        assertThat(rowsOf(1)).isEmpty();
        assertThat(timer(Stage.A2).count()).isEqualTo(1);
    }

    @Test
    void 앞단_대기는_클라이언트가_보낸_시각부터_앱_진입까지다() {
        advance(30);
        long arrival = nanos.get();
        long sentEpochMs = (BASE_EPOCH_US + 30_000) / 1000 - 12; // 진입 12ms 전에 보냈다
        recorder.beginWork(Stage.A1);
        recorder.frontWait(sentEpochMs, arrival);
        recorder.bindOrder(1, 10, "c-1", "AAA");
        recorder.flushRequest();

        assertThat(ms(Stage.A0)).isEqualTo(12.0);
        assertThat(rowsOf(1)).containsExactly(
                "1,10,c-1,AAA,0,A0," + (BASE_EPOCH_US + 18_000) + "," + (BASE_EPOCH_US + 30_000) + ",12000");
    }

    @Test
    void 측정을_끄면_앞단_대기를_기록하지_않는다() {
        recorder = newRecorder(false, 100);
        recorder.beginWork(Stage.A1);
        recorder.frontWait(BASE_EPOCH_US / 1000, nanos.get());
        recorder.bindOrder(1, 10, "c-1", "AAA");
        recorder.flushRequest();

        assertThat(timer(Stage.A0).count()).isZero();
    }

    @Test
    void 커밋_구간은_마지막_쓰기가_끝난_뒤부터_트랜잭션이_돌아온_때까지다() {
        acceptOrder(1, 10);

        assertThat(ms(Stage.A6)).isEqualTo(2.0);
    }

    @Test
    void 대기열_대기는_넣은_때부터_워커가_꺼낸_때까지다() {
        acceptOrder(1, 10);
        advance(7);
        recorder.beginWork(Stage.C0);
        recorder.flushBatch(List.of(1L));

        assertThat(ms(Stage.B)).isEqualTo(7.0);
    }

    @Test
    void 배치의_주문은_같은_체결_구간_값을_받는다() {
        acceptOrder(1, 10);
        acceptOrder(2, 11);
        recorder.beginWork(Stage.C0);
        recorder.time(Stage.C1, () -> advance(2));
        recorder.time(Stage.C2A, () -> advance(1));
        recorder.time(Stage.C2B, () -> advance(4));
        advance(3);
        recorder.commitSince(Stage.C2C, Stage.C2B);
        recorder.flushBatch(List.of(1L, 2L));

        for (Stage s : List.of(Stage.C1, Stage.C2A, Stage.C2B, Stage.C2C)) {
            assertThat(timer(s).count()).as(s.name()).isEqualTo(2);
        }
        assertThat(ms(Stage.C2B)).isEqualTo(8.0);
        List<String> c1 = rowsOf(1).stream().filter(r -> r.contains(",C")).map(r -> r.substring(r.indexOf(",C"))).toList();
        List<String> c2 = rowsOf(2).stream().filter(r -> r.contains(",C")).map(r -> r.substring(r.indexOf(",C"))).toList();
        assertThat(c1).hasSize(4).isEqualTo(c2);
        assertThat(rowsOf(1)).allMatch(r -> r.startsWith("1,10,c-1,AAA,2,"));
    }

    @Test
    void 워커가_처리하지_않고_버린_주문은_대기열_대기를_기록하지_않는다() {
        acceptOrder(1, 10);
        recorder.discardQueued(1);
        recorder.beginWork(Stage.C0);
        recorder.flushBatch(List.of(1L));

        assertThat(timer(Stage.B).count()).isZero();
    }

    @Test
    void 알림_구간은_주문_계좌의_첫_알림만_주문별_기록에_넣는다() {
        acceptOrder(1, 10);
        long signaled = nanos.get();
        advance(1);
        long drain = nanos.get();
        advance(2);
        long q = nanos.get();
        advance(1);
        long s = nanos.get();
        recorder.notificationSent(1, 10, signaled, drain, drain, q, q, s);
        recorder.notificationSent(1, 10, signaled, drain, drain, q, q, s); // 같은 주문 두 번째 알림
        recorder.notificationSent(1, 99, signaled, drain, drain, q, q, s); // 상대 계좌 알림

        assertThat(timer(Stage.D1).count()).isEqualTo(3);
        assertThat(ms(Stage.D2)).isEqualTo(6.0);
        assertThat(rowsOf(1).stream().filter(r -> r.contains(",D"))).hasSize(3);
    }

    @Test
    void 신호_없이_보낸_알림은_송신_대기를_기록하지_않는다() {
        recorder.notificationSent(1, 10, 0, 5, 5, 6, 6, 7);

        assertThat(timer(Stage.D1).count()).isZero();
        assertThat(timer(Stage.D2).count()).isEqualTo(1);
    }

    @Test
    void 기록_상한을_넘으면_더_기록하지_않고_센다() {
        recorder = newRecorder(true, 1);
        acceptOrder(1, 10);
        acceptOrder(2, 11);

        assertThat(rowsOf(1)).isNotEmpty();
        assertThat(rowsOf(2)).isEmpty();
        assertThat(meters.get("order.trace.dropped").counter().count()).isEqualTo(1.0);
        assertThat(timer(Stage.A2).count()).isEqualTo(2);
    }

    @Test
    void 비우면_주문별_기록이_없어지고_다시_상한까지_기록한다() {
        recorder = newRecorder(true, 1);
        acceptOrder(1, 10);
        recorder.clear();
        acceptOrder(2, 11);

        assertThat(rowsOf(1)).isEmpty();
        assertThat(rowsOf(2)).isNotEmpty();
    }

    @Test
    void 작업_밖에서_재면_기록_없이_실행만_한다() {
        Integer result = recorder.time(Stage.C1, () -> {
            advance(3);
            return 42;
        });

        assertThat(result).isEqualTo(42);
        assertThat(timer(Stage.C1).count()).isZero();
    }

    @Test
    void 커밋하면_트랜잭션_종류별로_센다() {
        recorder.committed(OrderStageRecorder.T1);
        recorder.committed(OrderStageRecorder.T2);
        recorder.committed(OrderStageRecorder.T2);

        assertThat(meters.get("db.commits").tag("tx", "T2").counter().count()).isEqualTo(2.0);
    }
}
