package com.example.stocksinglewas.matching.engine;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.PessimisticLockingFailureException;

import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Timer;

import com.example.stocksinglewas.global.config.MatchingProperties;
import com.example.stocksinglewas.global.measure.OrderStageRecorder;
import com.example.stocksinglewas.global.measure.Stage;
import com.example.stocksinglewas.order.dao.OrderDao;
import com.example.stocksinglewas.order.entity.Order;
import com.example.stocksinglewas.order.entity.OrderStatus;
import com.example.stocksinglewas.matching.service.MatchConfirmService;
import com.example.stocksinglewas.notification.service.NotificationPushService;

/**
 * 종목체결워커. 종목 하나에 스레드 하나이며, 이 스레드만 그 종목의 호가창을 바꾼다.
 *
 * <p>배치 처리(ADR 0016): 대기열에서 1건을 꺼낸 뒤 그 순간 쌓여 있는 주문을 기다리지 않고 최대
 * {@code confirmBatchSize - 1}건 더 꺼내 한 배치로 묶는다. 배치의 주문을 차례로 계획하고 호가창에 먼저 반영한 뒤,
 * T2 한 번({@link MatchConfirmService#confirmBatch})으로 확정한다. 커밋이 성공하면 관련 계좌 전체에 알림 신호를 주고,
 * 실패하면 반영한 계획을 역순으로 되돌린 뒤 그 주문들을 아래의 한 건 처리로 다시 처리한다. 처리할 주문이 1건이면 한 건 처리를 쓴다.
 *
 * <p>주문 하나의 처리 순서(한 건 처리, ADR 0007):
 * <ol>
 *   <li>DB에서 주문을 읽는다. RECEIVED가 아니면 이미 처리된 중복 전달이므로 건너뛴다.</li>
 *   <li>호가창을 바꾸지 않고 체결 계획을 만든다.</li>
 *   <li>체결확정Service로 T2를 커밋한다. 데드락이면 T2 전체를 다시 시도한다.</li>
 *   <li>커밋이 성공한 뒤에만 계획을 호가창에 반영하고 처리순번을 하나 올린다.</li>
 *   <li>관련 계좌에 알림 신호를 준다. 전송은 송신 스레드가 하므로 워커는 기다리지 않는다.</li>
 * </ol>
 * T2가 실패하면 계획을 버리기만 하면 되므로 호가창은 그대로다.
 */
public final class SymbolWorker {

    private static final Logger log = LoggerFactory.getLogger(SymbolWorker.class);

    public enum Outcome { APPLIED, SKIPPED }

    public enum State { CREATED, RUNNING, STOPPED, FAILED }

    private final String symbolCode;
    private final SymbolQueue queue;
    private final OrderBook book;
    private final OrderDao orders;
    private final MatchConfirmService confirm;
    private final NotificationPushService push;
    private final MatchingProperties props;
    // 체결 확정(T2) 한 번의 시간(배치면 배치 전체). 커밋까지 포함하려고 트랜잭션 프록시 바깥에서 잰다. 병목 분석용
    private final Timer confirmTimer;
    // 한 번에 꺼낸 주문 수(배치 크기). 부하에 따라 배치가 얼마나 커지는지 본다
    private final DistributionSummary batchSize;
    private final OrderStageRecorder recorder;

    // 워커 스레드만 쓰고, 감시·메트릭이 다른 스레드에서 읽는다
    private volatile long nextSeq;
    private volatile boolean busy;
    private volatile boolean running;
    private volatile State state = State.CREATED;
    private Thread thread;

    public SymbolWorker(String symbolCode, SymbolQueue queue, OrderBook book, long nextSeq,
                        OrderDao orders, MatchConfirmService confirm, NotificationPushService push,
                        MatchingProperties props, Timer confirmTimer, DistributionSummary batchSize,
                        OrderStageRecorder recorder) {
        this.recorder = recorder;
        this.symbolCode = symbolCode;
        this.queue = queue;
        this.book = book;
        this.nextSeq = nextSeq;
        this.orders = orders;
        this.confirm = confirm;
        this.push = push;
        this.props = props;
        this.confirmTimer = confirmTimer;
        this.batchSize = batchSize;
    }

    /** 주문 하나를 처리한다. 예외가 나면 호가창과 순번은 바뀌지 않는다. */
    public Outcome process(long orderId) {
        busy = true;
        try {
            return doProcess(orderId);
        } finally {
            busy = false;
        }
    }

    private Outcome doProcess(long orderId) {
        Optional<Order> found = recorder.time(Stage.C1, () -> orders.findById(orderId));
        if (found.isEmpty() || found.get().status() != OrderStatus.RECEIVED) {
            return Outcome.SKIPPED;
        }
        return processOne(found.get());
    }

    /** 한 건 처리: 계획 → T2 → 커밋 성공 후 반영(ADR 0007). */
    private Outcome processOne(Order o) {
        MatchPlan plan = book.plan(incomingOf(o), nextSeq);
        if (!confirmWithRetry(plan)) {
            return Outcome.SKIPPED;
        }
        book.apply(plan);
        nextSeq++;
        push.signal(plan.accountIds());
        return Outcome.APPLIED;
    }

    /**
     * 꺼낸 주문 묶음을 처리한다(ADR 0016). 없거나 RECEIVED가 아니거나 묶음 안에서 중복된 주문은 뺀다.
     * 예외가 나면(한 건 처리로 다시 했는데도 실패) 호가창과 순번은 커밋된 주문까지만 반영된 상태다.
     */
    void processBatch(List<Long> orderIds) {
        batchSize.record(orderIds.size());
        busy = true;
        // 구간 측정(ADR 0017): 배치 하나가 작업 하나다. 처리한 주문은 모두 이 배치의 체결 구간 값을 받는다
        recorder.beginWork(Stage.C0);
        try {
            doProcessBatch(orderIds);
        } finally {
            recorder.endWork();
            busy = false;
        }
    }

    private void doProcessBatch(List<Long> orderIds) {
        List<Order> pending = recorder.time(Stage.C1, () -> receivedInOrder(orderIds));
        if (pending.size() < orderIds.size()) {
            Set<Long> kept = new HashSet<>();
            pending.forEach(o -> kept.add(o.id()));
            orderIds.stream().filter(id -> !kept.contains(id)).forEach(recorder::discardQueued);
        }
        if (pending.isEmpty()) {
            return;
        }
        if (pending.size() == 1) {
            long id = pending.get(0).id();
            if (processOne(pending.get(0)) == Outcome.APPLIED) {
                recorder.flushBatch(List.of(id));
            } else {
                recorder.discardQueued(id);
            }
            return;
        }

        long startSeq = nextSeq;
        List<MatchPlan> applied = new ArrayList<>(pending.size());
        try {
            // 뒤 주문이 앞 주문의 결과를 보도록 계획마다 바로 반영한다. 호가창은 이 스레드만 보므로 커밋 전 상태가 밖으로 새지 않는다
            for (Order o : pending) {
                MatchPlan plan = book.plan(incomingOf(o), nextSeq);
                book.apply(plan);
                applied.add(plan);
                nextSeq++;
            }
            confirmBatchWithRetry(applied);
        } catch (RuntimeException e) {
            rollback(applied, startSeq);
            log.warn("batch of {} orders on {} failed ({}); processing them one by one",
                    pending.size(), symbolCode, e.toString());
            // 실패한 배치의 구간은 버리고, 주문마다 다시 처리한 구간을 기록한다. 대기열 대기 끝은 처음 꺼낸 때다
            long dequeuedAt = recorder.workStart();
            for (Order o : pending) {
                recorder.beginWork(Stage.C0, dequeuedAt);
                if (doProcess(o.id()) == Outcome.APPLIED) {
                    recorder.flushBatch(List.of(o.id()));
                } else {
                    recorder.discardQueued(o.id());
                }
            }
            return;
        }
        recorder.flushBatch(pending.stream().map(Order::id).toList());
        push.signal(accountsOf(applied));
    }

    /** 꺼낸 순서를 유지하며 중복을 빼고, DB에서 한 번에 읽어 RECEIVED인 주문만 남긴다. */
    private List<Order> receivedInOrder(List<Long> orderIds) {
        LinkedHashSet<Long> unique = new LinkedHashSet<>(orderIds);
        Map<Long, Order> found = new HashMap<>();
        if (unique.size() == 1) {
            orders.findById(unique.getFirst()).ifPresent(o -> found.put(o.id(), o));
        } else {
            orders.findByIds(unique).forEach(o -> found.put(o.id(), o));
        }
        List<Order> result = new ArrayList<>(unique.size());
        for (long id : unique) {
            Order o = found.get(id);
            if (o != null && o.status() == OrderStatus.RECEIVED) {
                result.add(o);
            }
        }
        return result;
    }

    /** 반영한 계획을 역순으로 되돌리고 순번을 배치 시작 값으로 돌린다. */
    private void rollback(List<MatchPlan> applied, long startSeq) {
        for (int i = applied.size() - 1; i >= 0; i--) {
            book.unapply(applied.get(i));
        }
        nextSeq = startSeq;
    }

    private static List<Long> accountsOf(List<MatchPlan> plans) {
        TreeSet<Long> ids = new TreeSet<>();
        plans.forEach(plan -> ids.addAll(plan.accountIds()));
        return List.copyOf(ids);
    }

    private static IncomingOrder incomingOf(Order o) {
        return new IncomingOrder(o.id(), o.accountId(), o.side(), o.limitPrice(), o.quantity());
    }

    /**
     * 대기열이 넘친 동안 DB의 RECEIVED를 ID 순으로 한 묶음 처리한다(ADR 0005 ①).
     * 비어 있으면 넘침을 해제하고 한 번 더 조회한다. 해제 직전에 DB에만 남은 주문을 놓치지 않기 위해서다.
     * 그 사이 큐와 DB 양쪽에 들어간 주문은 두 번째 처리에서 RECEIVED가 아니므로 건너뛴다.
     */
    void drainFromDb() {
        List<Long> ids = orders.findReceivedIds(symbolCode, props.drainBatchSize());
        if (ids.isEmpty()) {
            queue.clearOverflow();
            ids = orders.findReceivedIds(symbolCode, props.drainBatchSize());
            if (ids.isEmpty()) {
                return;
            }
            queue.markOverflow();
        }
        int size = props.confirmBatchSize();
        for (int from = 0; from < ids.size(); from += size) {
            processBatch(ids.subList(from, Math.min(from + size, ids.size())));
        }
    }

    private void confirmBatchWithRetry(List<MatchPlan> plans) {
        for (int attempt = 0; ; attempt++) {
            try {
                Timer.Sample sample = Timer.start();
                try {
                    confirm.confirmBatch(symbolCode, plans);
                    committed();
                    return;
                } finally {
                    sample.stop(confirmTimer);
                }
            } catch (PessimisticLockingFailureException e) {
                if (attempt >= props.deadlockMaxRetries()) {
                    throw e;
                }
                log.info("deadlock on batch of {} orders ({}), retrying T2", plans.size(), symbolCode);
                sleep(props.deadlockRetryDelay());
            }
        }
    }

    private boolean confirmWithRetry(MatchPlan plan) {
        for (int attempt = 0; ; attempt++) {
            try {
                Timer.Sample sample = Timer.start();
                try {
                    boolean applied = confirm.confirm(symbolCode, plan);
                    committed();
                    return applied;
                } finally {
                    sample.stop(confirmTimer);
                }
            } catch (PessimisticLockingFailureException e) {
                if (attempt >= props.deadlockMaxRetries()) {
                    throw e;
                }
                log.info("deadlock on order {} ({}), retrying T2", plan.incoming().orderId(), symbolCode);
                sleep(props.deadlockRetryDelay());
            }
        }
    }

    /** T2가 커밋되어 돌아온 직후: 커밋 구간(마지막 기록이 끝난 때부터 지금까지)과 커밋 수. */
    private void committed() {
        recorder.commitSince(Stage.C2C, Stage.C2B);
        recorder.committed(OrderStageRecorder.T2);
    }

    public long nextSeq() {
        return nextSeq;
    }

    public State state() {
        return state;
    }

    /** 주문 하나를 처리하는 중인지. 감시가 "엔진이 쉬는데 미처리 주문이 있다"를 판정할 때 쓴다. */
    public boolean busy() {
        return busy;
    }

    public void start() {
        running = true;
        state = State.RUNNING;
        thread = Thread.ofPlatform().name("worker-" + symbolCode).start(this::loop);
    }

    /** 처리 중인 주문을 끝낸 뒤 멈춘다. */
    public void stop() {
        running = false;
        if (thread == null) {
            return;
        }
        try {
            thread.join(props.pollTimeout().multipliedBy(20).toMillis());
            if (thread.isAlive()) {
                thread.interrupt();
                thread.join();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void loop() {
        try {
            while (running) {
                Long orderId = queue.poll(props.pollTimeout());
                if (orderId != null) {
                    // 기다리지 않고 지금 쌓여 있는 만큼만 더 꺼낸다. 한가하면 1건, 밀릴수록 커진다
                    List<Long> batch = new ArrayList<>();
                    batch.add(orderId);
                    batch.addAll(queue.drain(props.confirmBatchSize() - 1));
                    processBatch(batch);
                } else if (queue.overflowed()) {
                    drainFromDb();
                }
            }
            state = State.STOPPED;
        } catch (InterruptedException e) {
            state = State.STOPPED;
        } catch (RuntimeException e) {
            // DB와 메모리가 어긋났거나 복구할 수 없는 오류. 이 종목만 멈춘다. 종목 단위 복구는 7단계.
            state = State.FAILED;
            log.error("symbol worker {} stopped; orders stay RECEIVED in DB", symbolCode, e);
        }
    }

    private static void sleep(Duration delay) {
        try {
            Thread.sleep(delay);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting to retry", e);
        }
    }
}
