package com.example.stocksinglewas.matching.engine;

import static com.example.stocksinglewas.order.entity.Side.BUY;
import static com.example.stocksinglewas.order.entity.Side.SELL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.CannotAcquireLockException;

import com.example.stocksinglewas.global.config.MatchingProperties;
import com.example.stocksinglewas.global.config.MeasureProperties;
import com.example.stocksinglewas.global.measure.OrderStageRecorder;
import com.example.stocksinglewas.global.measure.Stage;
import com.example.stocksinglewas.order.dao.OrderDao;
import com.example.stocksinglewas.order.entity.Order;
import com.example.stocksinglewas.order.entity.OrderStatus;
import com.example.stocksinglewas.order.entity.Side;
import com.example.stocksinglewas.matching.engine.SymbolWorker.Outcome;
import com.example.stocksinglewas.matching.service.MatchConfirmService;
import com.example.stocksinglewas.notification.service.NotificationPushService;

import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * 종목체결워커: 주문을 읽어 계획 → T2 커밋 → 커밋 성공 후에만 호가창 반영.
 * DB가 결과를 정하지 않는 순서·실패 처리 규칙이므로 DAO와 체결확정Service를 mock으로 대신한다.
 */
class SymbolWorkerTest {

    static final MatchingProperties PROPS =
            new MatchingProperties(100, 10, Duration.ofMillis(10), 2, Duration.ZERO, false, 100);

    OrderDao orders;
    MatchConfirmService confirm;
    NotificationPushService push;
    SimpleMeterRegistry meters;
    Timer confirmTimer;
    DistributionSummary batchSize;
    OrderStageRecorder recorder;
    SymbolQueue queue;
    OrderBook book;
    SymbolWorker worker;
    /** mock DAO가 돌려줄 주문들. findById와 findByIds가 같은 내용을 본다. */
    final Map<Long, Order> db = new HashMap<>();

    @BeforeEach
    void setUp() {
        orders = mock(OrderDao.class);
        confirm = mock(MatchConfirmService.class);
        push = mock(NotificationPushService.class);
        meters = new SimpleMeterRegistry();
        confirmTimer = meters.timer("matching.confirm");
        batchSize = meters.summary("matching.batch.size");
        recorder = new OrderStageRecorder(meters, new MeasureProperties(false, 10));
        queue = new SymbolQueue(PROPS.queueCapacity());
        book = new OrderBook();
        worker = newWorker(PROPS);
        when(confirm.confirm(anyString(), any())).thenReturn(true);
        when(orders.findByIds(any())).thenAnswer(inv -> {
            Collection<Long> ids = inv.getArgument(0);
            return ids.stream().distinct().map(db::get).filter(Objects::nonNull).toList();
        });
    }

    SymbolWorker newWorker(MatchingProperties props) {
        return new SymbolWorker("AAA", queue, book, 10, orders, confirm, push, props, confirmTimer, batchSize, recorder);
    }

    void received(long id, long account, Side side, long price, int qty) {
        stored(new Order(id, account, "AAA", "c" + id, side, price, qty, qty, OrderStatus.RECEIVED, null, null));
    }

    void stored(Order order) {
        db.put(order.id(), order);
        when(orders.findById(order.id())).thenReturn(Optional.of(order));
    }

    @SuppressWarnings("unchecked")
    List<MatchPlan> capturedBatch() {
        ArgumentCaptor<List<MatchPlan>> plans = ArgumentCaptor.forClass(List.class);
        verify(confirm).confirmBatch(eq("AAA"), plans.capture());
        return plans.getValue();
    }

    // --- 성공 ---

    @Test
    void 상대가_없으면_커밋_후_다음_처리순번으로_대기_등록된다() {
        received(1, 100, BUY, 1_000, 5);

        assertThat(worker.process(1)).isEqualTo(Outcome.APPLIED);

        assertThat(book.orders(BUY)).containsExactly(new RestingOrder(1, 100, BUY, 1_000, 5, 10));
        assertThat(worker.nextSeq()).isEqualTo(11);
    }

    @Test
    void 체결된_주문은_커밋_후_호가창에_반영된다() {
        book.add(new RestingOrder(1, 100, SELL, 1_000, 5, 3));
        received(2, 200, BUY, 1_000, 5);

        worker.process(2);

        ArgumentCaptor<MatchPlan> plan = ArgumentCaptor.forClass(MatchPlan.class);
        verify(confirm).confirm(eq("AAA"), plan.capture());
        assertThat(plan.getValue().fills()).hasSize(1);
        assertThat(plan.getValue().seq()).isEqualTo(10);
        assertThat(book.orders(SELL)).isEmpty();
    }

    @Test
    void 데드락이_나면_T2_전체를_다시_시도한다() {
        received(1, 100, BUY, 1_000, 5);
        when(confirm.confirm(anyString(), any()))
                .thenThrow(new CannotAcquireLockException("deadlock"))
                .thenReturn(true);

        assertThat(worker.process(1)).isEqualTo(Outcome.APPLIED);

        verify(confirm, times(2)).confirm(anyString(), any());
        assertThat(book.orders(BUY)).hasSize(1);
    }

    @Test
    void 커밋_후_관련_계좌들에_알림_신호를_보낸다() {
        book.add(new RestingOrder(1, 100, SELL, 1_000, 5, 3));
        received(2, 200, BUY, 1_000, 5);

        worker.process(2);

        verify(push).signal(List.of(100L, 200L));
    }

    @Test
    void 체결_확정은_커밋까지_포함한_시간을_시도마다_기록한다() {
        received(1, 100, BUY, 1_000, 5);
        when(confirm.confirm(anyString(), any()))
                .thenThrow(new CannotAcquireLockException("deadlock"))
                .thenReturn(true);

        worker.process(1);

        assertThat(confirmTimer.count()).as("데드락 1회 + 성공 1회").isEqualTo(2);
    }

    @Test
    void 이미_처리된_주문은_체결_확정을_하지_않아_시간도_기록하지_않는다() {
        when(orders.findById(1L)).thenReturn(Optional.of(new Order(1L, 100, "AAA", "c1", BUY, 1_000,
                5, 5, OrderStatus.OPEN, 3L, null)));

        worker.process(1);

        assertThat(confirmTimer.count()).isZero();
    }

    // --- 건너뛰기: 중복 전달 ---

    @Test
    void 이미_처리된_주문이_다시_오면_건너뛴다() {
        when(orders.findById(1L)).thenReturn(Optional.of(new Order(1L, 100, "AAA", "c1", BUY, 1_000,
                5, 5, OrderStatus.OPEN, 3L, null)));

        assertThat(worker.process(1)).isEqualTo(Outcome.SKIPPED);

        verify(confirm, never()).confirm(anyString(), any());
        assertThat(worker.nextSeq()).isEqualTo(10);
    }

    @Test
    void 없는_주문번호는_건너뛴다() {
        when(orders.findById(1L)).thenReturn(Optional.empty());

        assertThat(worker.process(1)).isEqualTo(Outcome.SKIPPED);
    }

    @Test
    void 커밋_시점에_이미_처리된_주문이면_호가창을_건드리지_않는다() {
        received(1, 100, BUY, 1_000, 5);
        when(confirm.confirm(anyString(), any())).thenReturn(false);

        assertThat(worker.process(1)).isEqualTo(Outcome.SKIPPED);

        assertThat(book.orders(BUY)).isEmpty();
        assertThat(worker.nextSeq()).isEqualTo(10);
        verify(push, never()).signal(any());
    }

    // --- 실패: 호가창과 순번은 그대로 ---

    @Test
    void 커밋이_실패하면_호가창과_처리순번이_그대로다() {
        book.add(new RestingOrder(1, 100, SELL, 1_000, 5, 3));
        List<RestingOrder> before = book.orders(SELL);
        received(2, 200, BUY, 1_000, 5);
        when(confirm.confirm(anyString(), any())).thenThrow(new IllegalStateException("db mismatch"));

        assertThatThrownBy(() -> worker.process(2)).isInstanceOf(IllegalStateException.class);

        assertThat(book.orders(SELL)).isEqualTo(before);
        assertThat(worker.nextSeq()).isEqualTo(10);
        verify(push, never()).signal(any());
    }

    @Test
    void 데드락_재시도_횟수를_넘기면_포기하고_호가창은_그대로다() {
        received(1, 100, BUY, 1_000, 5);
        when(confirm.confirm(anyString(), any())).thenThrow(new CannotAcquireLockException("deadlock"));

        assertThatThrownBy(() -> worker.process(1)).isInstanceOf(CannotAcquireLockException.class);

        verify(confirm, times(1 + PROPS.deadlockMaxRetries())).confirm(anyString(), any());
        assertThat(book.orders(BUY)).isEmpty();
    }

    // --- 마이크로 배치: 쌓인 주문을 T2 한 번에 (ADR 0016) ---

    @Test
    void 쌓인_주문을_한_번의_확정으로_묶고_처리_순서대로_순번을_붙인다() {
        book.add(new RestingOrder(1, 100, SELL, 1_000, 10, 3));
        received(2, 200, BUY, 1_000, 4);
        received(3, 201, BUY, 1_000, 6);
        received(4, 202, BUY, 900, 5);

        worker.processBatch(List.of(2L, 3L, 4L));

        List<MatchPlan> plans = capturedBatch();
        assertThat(plans).extracting(p -> p.incoming().orderId()).containsExactly(2L, 3L, 4L);
        assertThat(plans).extracting(MatchPlan::seq).containsExactly(10L, 11L, 12L);
        // 뒤 계획은 앞 계획이 남긴 잔량(6)을 본다
        assertThat(plans.get(1).counterparties()).singleElement()
                .satisfies(c -> assertThat(c.before().remaining()).isEqualTo(6));
        verify(confirm, never()).confirm(anyString(), any());
        assertThat(book.orders(SELL)).isEmpty();
        assertThat(book.orders(BUY)).containsExactly(new RestingOrder(4, 202, BUY, 900, 5, 12));
        assertThat(worker.nextSeq()).isEqualTo(13);
    }

    @Test
    void 배치가_커밋된_뒤_관련_계좌_전체에_알림_신호를_한_번_보낸다() {
        book.add(new RestingOrder(1, 100, SELL, 1_000, 10, 3));
        received(2, 201, BUY, 1_000, 4);
        received(3, 200, BUY, 1_000, 6);

        worker.processBatch(List.of(2L, 3L));

        verify(push).signal(List.of(100L, 200L, 201L));
    }

    @Test
    void 배치_안의_중복_주문번호와_이미_처리된_주문은_빼고_묶는다() {
        received(2, 200, BUY, 900, 4);
        received(3, 201, BUY, 900, 6);
        stored(new Order(5L, 202, "AAA", "c5", BUY, 900, 5, 5, OrderStatus.OPEN, 7L, null));

        worker.processBatch(List.of(2L, 2L, 3L, 5L, 9L));

        assertThat(capturedBatch()).extracting(p -> p.incoming().orderId()).containsExactly(2L, 3L);
        assertThat(worker.nextSeq()).isEqualTo(12);
    }

    @Test
    void 처리할_주문이_한_건이면_기존_한_건_확정을_쓴다() {
        received(2, 200, BUY, 900, 4);
        stored(new Order(5L, 202, "AAA", "c5", BUY, 900, 5, 5, OrderStatus.OPEN, 7L, null));

        worker.processBatch(List.of(2L, 5L));

        verify(confirm).confirm(eq("AAA"), any());
        verify(confirm, never()).confirmBatch(anyString(), any());
        assertThat(book.orders(BUY)).hasSize(1);
    }

    @Test
    void 배치마다_꺼낸_주문_수를_기록한다() {
        received(2, 200, BUY, 900, 4);
        received(3, 201, BUY, 900, 6);
        received(4, 202, BUY, 900, 1);
        received(5, 203, BUY, 900, 1);

        worker.processBatch(List.of(2L, 3L, 4L));
        worker.processBatch(List.of(5L));

        assertThat(batchSize.count()).isEqualTo(2);
        assertThat(batchSize.totalAmount()).isEqualTo(4);
    }

    // --- 구간 측정(ADR 0017) ---

    long stageCount(Stage stage) {
        return meters.get("order.stage").tag("stage", stage.name()).timer().count();
    }

    double t2Commits() {
        return meters.get("db.commits").tag("tx", "T2").counter().count();
    }

    @Test
    void 배치를_처리하면_주문마다_대기열_대기와_재조회_구간을_기록하고_T2_커밋을_한_번_센다() {
        received(2, 200, BUY, 900, 4);
        received(3, 201, BUY, 900, 6);
        recorder.enqueued(2);
        recorder.enqueued(3);

        worker.processBatch(List.of(2L, 3L));

        assertThat(stageCount(Stage.B)).isEqualTo(2);
        assertThat(stageCount(Stage.C1)).isEqualTo(2);
        assertThat(t2Commits()).isEqualTo(1.0);
    }

    @Test
    void 한_건_처리도_대기열_대기와_재조회_구간을_기록하고_T2_커밋을_센다() {
        received(2, 200, BUY, 900, 4);
        recorder.enqueued(2);

        worker.processBatch(List.of(2L));

        assertThat(stageCount(Stage.B)).isEqualTo(1);
        assertThat(stageCount(Stage.C1)).isEqualTo(1);
        assertThat(t2Commits()).isEqualTo(1.0);
    }

    @Test
    void 이미_처리되어_건너뛴_주문은_구간을_기록하지_않는다() {
        stored(new Order(2L, 200, "AAA", "c2", BUY, 900, 4, 4, OrderStatus.OPEN, 5L, null));
        recorder.enqueued(2);

        worker.processBatch(List.of(2L));
        // 대기열 시각도 지워져, 나중에 다른 작업이 이 주문을 기록해도 대기열 대기가 없다
        recorder.beginWork(Stage.C0);
        recorder.flushBatch(List.of(2L));

        assertThat(stageCount(Stage.B)).isZero();
        assertThat(t2Commits()).isZero();
    }

    @Test
    void 배치가_실패해_한_건씩_다시_처리하면_주문마다_그_처리의_구간을_기록한다() {
        received(2, 200, BUY, 1_000, 4);
        received(3, 201, BUY, 1_000, 6);
        recorder.enqueued(2);
        recorder.enqueued(3);
        doThrow(new IllegalStateException("db mismatch")).when(confirm).confirmBatch(anyString(), any());

        worker.processBatch(List.of(2L, 3L));

        assertThat(stageCount(Stage.B)).isEqualTo(2);
        // 실패한 배치의 재조회는 버리고, 한 건씩 다시 읽은 재조회만 주문마다 하나
        assertThat(stageCount(Stage.C1)).isEqualTo(2);
        assertThat(t2Commits()).isEqualTo(2.0);
    }

    @Test
    void 배치_데드락은_배치째_다시_시도한다() {
        received(2, 200, BUY, 900, 4);
        received(3, 201, BUY, 900, 6);
        doThrow(new CannotAcquireLockException("deadlock")).doNothing()
                .when(confirm).confirmBatch(anyString(), any());

        worker.processBatch(List.of(2L, 3L));

        verify(confirm, times(2)).confirmBatch(anyString(), any());
        verify(confirm, never()).confirm(anyString(), any());
        assertThat(book.orders(BUY)).hasSize(2);
        assertThat(confirmTimer.count()).as("배치 시도마다 1회").isEqualTo(2);
    }

    @Test
    void 배치_확정이_실패하면_호가창과_순번을_되돌리고_한_건씩_다시_처리한다() {
        book.add(new RestingOrder(1, 100, SELL, 1_000, 10, 3));
        received(2, 200, BUY, 1_000, 4);
        received(3, 201, BUY, 1_000, 6);
        doThrow(new IllegalStateException("db mismatch")).when(confirm).confirmBatch(anyString(), any());

        worker.processBatch(List.of(2L, 3L));

        ArgumentCaptor<MatchPlan> single = ArgumentCaptor.forClass(MatchPlan.class);
        verify(confirm, times(2)).confirm(eq("AAA"), single.capture());
        // 되돌린 호가창 위에서 다시 계획했으므로 순번과 상대 잔량이 처음과 같다
        assertThat(single.getAllValues()).extracting(MatchPlan::seq).containsExactly(10L, 11L);
        assertThat(single.getAllValues().get(0).counterparties()).singleElement()
                .satisfies(c -> assertThat(c.before().remaining()).isEqualTo(10));
        assertThat(book.orders(SELL)).isEmpty();
        assertThat(worker.nextSeq()).isEqualTo(12);
    }

    @Test
    void 배치_데드락이_재시도_한도를_넘으면_되돌리고_한_건씩_처리한다() {
        received(2, 200, BUY, 900, 4);
        received(3, 201, BUY, 900, 6);
        doThrow(new CannotAcquireLockException("deadlock")).when(confirm).confirmBatch(anyString(), any());

        worker.processBatch(List.of(2L, 3L));

        verify(confirm, times(1 + PROPS.deadlockMaxRetries())).confirmBatch(anyString(), any());
        verify(confirm, times(2)).confirm(anyString(), any());
        assertThat(book.orders(BUY)).hasSize(2);
    }

    @Test
    void 한_건씩_다시_처리하다_실패하면_예외가_나고_호가창은_배치_전_상태다() {
        book.add(new RestingOrder(1, 100, SELL, 1_000, 10, 3));
        List<RestingOrder> before = book.orders(SELL);
        received(2, 200, BUY, 1_000, 4);
        received(3, 201, BUY, 1_000, 6);
        doThrow(new IllegalStateException("db mismatch")).when(confirm).confirmBatch(anyString(), any());
        when(confirm.confirm(anyString(), any())).thenThrow(new IllegalStateException("db mismatch"));

        assertThatThrownBy(() -> worker.processBatch(List.of(2L, 3L))).isInstanceOf(IllegalStateException.class);

        assertThat(book.orders(SELL)).isEqualTo(before);
        assertThat(book.orders(BUY)).isEmpty();
        assertThat(worker.nextSeq()).isEqualTo(10);
        verify(push, never()).signal(any());
    }

    @Test
    void 워커는_대기열에_쌓인_주문을_기다리지_않고_한_번에_꺼내_묶는다() {
        received(2, 200, BUY, 900, 4);
        received(3, 201, BUY, 900, 6);
        received(4, 202, BUY, 900, 5);
        queue.offer(2);
        queue.offer(3);
        queue.offer(4);

        worker.start();
        try {
            verify(confirm, timeout(2_000)).confirmBatch(eq("AAA"), any());
        } finally {
            worker.stop();
        }

        assertThat(capturedBatch()).extracting(p -> p.incoming().orderId()).containsExactly(2L, 3L, 4L);
    }

    @Test
    void 배치_크기_상한을_넘는_주문은_나눠서_확정한다() {
        SymbolWorker small = newWorker(new MatchingProperties(100, 10, Duration.ofMillis(10), 2, Duration.ZERO,
                false, 2));
        queue.markOverflow();
        received(2, 200, BUY, 900, 4);
        received(3, 201, BUY, 900, 6);
        received(4, 202, BUY, 900, 5);
        when(orders.findReceivedIds("AAA", PROPS.drainBatchSize())).thenReturn(List.of(2L, 3L, 4L));

        small.drainFromDb();

        assertThat(capturedBatch()).extracting(p -> p.incoming().orderId()).containsExactly(2L, 3L);
        verify(confirm).confirm(eq("AAA"), any());
        assertThat(book.orders(BUY)).extracting(RestingOrder::seq).containsExactly(10L, 11L, 12L);
    }

    // --- 대기열 넘침: DB의 RECEIVED에서 이어 처리 (ADR 0005 ①) ---

    @Test
    void 넘침_중에는_DB의_미처리_주문을_처리하고_다_비면_넘침을_해제한다() {
        queue.markOverflow();
        received(1, 100, BUY, 1_000, 5);
        received(2, 101, BUY, 1_000, 5);
        when(orders.findReceivedIds("AAA", PROPS.drainBatchSize()))
                .thenReturn(List.of(1L, 2L))
                .thenReturn(List.of());

        worker.drainFromDb();
        worker.drainFromDb();

        assertThat(book.orders(BUY)).hasSize(2);
        assertThat(queue.overflowed()).isFalse();
    }

    @Test
    void 넘침_해제_중에_DB에_새_주문이_보이면_넘침을_유지한다() {
        queue.markOverflow();
        received(3, 100, BUY, 1_000, 5);
        when(orders.findReceivedIds("AAA", PROPS.drainBatchSize()))
                .thenReturn(List.of())
                .thenReturn(List.of(3L));

        worker.drainFromDb();

        assertThat(book.orders(BUY)).hasSize(1);
        assertThat(queue.overflowed()).isTrue();
    }
}
