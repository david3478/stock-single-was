package com.example.stocksinglewas.global.measure;

import java.io.IOException;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import java.util.function.LongUnaryOperator;
import java.util.function.Supplier;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import com.example.stocksinglewas.global.config.MeasureProperties;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * 주문구간기록기(ADR 0017). 주문 하나가 각 구간에서 쓴 시간을 히스토그램(`order.stage`)으로 모으고,
 * 측정 설정이 켜지면 주문별 구간 시작·끝 시각도 메모리에 모았다가 측정 뒤 CSV로 내보낸다.
 *
 * <p>스레드마다 "작업" 하나를 연다. HTTP 접수 요청 하나, 워커의 배치 하나가 작업이다. 작업 안에서 잰 구간을 모았다가
 * 작업이 끝날 때 주문에 붙인다. 배치면 그 배치의 모든 주문이 같은 체결 구간 값을 받는다(주문 관점).
 * 작업 밖에서 부른 {@link #time}은 기록 없이 실행만 한다.
 *
 * <p>DB 커넥션 획득 시간은 DataSource가 알려 준다({@link #connectionAcquired}). 작업이 정한 구간(접수 A1, 워커 C0)에
 * 합쳐 기록하고, 그 시간을 감싼 구간(A2, C1 등)에서는 뺀다.
 */
@Component
public class OrderStageRecorder {

    public static final String T1 = "T1";
    public static final String T2 = "T2";
    static final String CSV_HEADER = "order_id,account_id,client_order_id,symbol,batch_size,stage,start_us,end_us,net_us";

    private static final Stage[] STAGES = Stage.values();

    private final MeasureProperties props;
    private final LongSupplier nanoClock;
    private final long baseNanos;
    private final long baseEpochMicros;
    private final Map<Stage, Timer> timers = new EnumMap<>(Stage.class);
    private final Counter dropped;
    private final Counter t1Commits;
    private final Counter t2Commits;
    /** 대기열에 넣은 시각. 워커가 꺼내면 지운다. 넘침 중 DB에서 읽은 주문에는 없다 */
    private final Map<Long, Long> enqueuedAt = new ConcurrentHashMap<>();
    private final Map<Long, OrderTrace> traces = new ConcurrentHashMap<>();
    private final AtomicInteger traceCount = new AtomicInteger();
    private final ThreadLocal<Work> current = new ThreadLocal<>();

    @Autowired
    public OrderStageRecorder(MeterRegistry meters, MeasureProperties props) {
        this(meters, props, System::nanoTime, OrderStageRecorder::epochMicrosNow);
    }

    OrderStageRecorder(MeterRegistry meters, MeasureProperties props, LongSupplier nanoClock,
                       LongSupplier epochMicrosClock) {
        this.props = props;
        this.nanoClock = nanoClock;
        this.baseNanos = nanoClock.getAsLong();
        this.baseEpochMicros = epochMicrosClock.getAsLong();
        for (Stage s : STAGES) {
            timers.put(s, Timer.builder("order.stage")
                    .description("time one order spent in a stage (ADR 0017); batch orders share the batch's values")
                    .tag("stage", s.name())
                    .publishPercentileHistogram()
                    .minimumExpectedValue(Duration.ofMillis(1))
                    .maximumExpectedValue(Duration.ofSeconds(60))
                    .register(meters));
        }
        this.dropped = Counter.builder("order.trace.dropped")
                .description("orders not traced because the per-order trace reached its capacity")
                .register(meters);
        this.t1Commits = Counter.builder("db.commits").tag("tx", T1).description("committed transactions").register(meters);
        this.t2Commits = Counter.builder("db.commits").tag("tx", T2).description("committed transactions").register(meters);
    }

    private static long epochMicrosNow() {
        Instant now = Instant.now();
        return now.getEpochSecond() * 1_000_000L + now.getNano() / 1_000;
    }

    public long now() {
        return nanoClock.getAsLong();
    }

    // ---- 작업 ----

    /** 이 스레드에서 작업을 연다. 커넥션 획득 시간은 {@code connectionStage}로 기록한다. */
    public void beginWork(Stage connectionStage) {
        beginWork(connectionStage, now());
    }

    /** 시작 시각을 정해 작업을 연다. 워커가 실패한 배치를 한 건씩 다시 처리할 때, 꺼낸 시각을 유지하려고 쓴다. */
    public void beginWork(Stage connectionStage, long startNanos) {
        current.set(new Work(connectionStage, startNanos));
    }

    /** 이 스레드의 작업 시작 시각. 작업이 없으면 지금. */
    public long workStart() {
        Work w = current.get();
        return w == null ? now() : w.startNanos;
    }

    /** 기록하지 않고 작업을 버린다. */
    public void endWork() {
        current.remove();
    }

    public void time(Stage stage, Runnable body) {
        time(stage, () -> {
            body.run();
            return null;
        });
    }

    /**
     * 구간을 잰다. 시작·끝은 호출 그대로 남기고(안의 커넥션 획득 구간이 겹쳐 보인다),
     * 구간 값(히스토그램, CSV의 net_us)에서는 안에서 생긴 커넥션 획득 시간을 뺀다.
     */
    public <T> T time(Stage stage, Supplier<T> body) {
        Work w = current.get();
        if (w == null) {
            return body.get();
        }
        long start = now();
        long connBefore = w.connNanos;
        try {
            return body.get();
        } finally {
            w.add(stage, start, now(), w.connNanos - connBefore);
        }
    }

    /** DataSource가 커넥션을 내준 뒤 부른다. */
    public void connectionAcquired(long startNanos, long endNanos) {
        Work w = current.get();
        if (w == null) {
            return;
        }
        w.connNanos += endNanos - startNanos;
        w.add(w.connectionStage, startNanos, endNanos);
    }

    /** 커밋 구간: {@code after} 구간이 마지막으로 끝난 때부터 지금까지. 트랜잭션 호출이 돌아온 직후 부른다. */
    public void commitSince(Stage commit, Stage after) {
        Work w = current.get();
        if (w == null) {
            return;
        }
        long lastEnd = w.lastEnd(after);
        if (lastEnd >= 0) {
            w.add(commit, lastEnd, now());
        }
    }

    // ---- 접수(HTTP 스레드) ----

    /** 앞단 대기. 클라이언트가 보낸 시각(epoch ms, 다른 서버의 시계)부터 앱 진입까지. 측정 설정이 켜졌을 때만. */
    public void frontWait(long clientSentEpochMillis, long arrivalNanos) {
        Work w = current.get();
        if (w == null || !props.enabled()) {
            return;
        }
        long sentNanos = baseNanos + (clientSentEpochMillis * 1_000 - baseEpochMicros) * 1_000;
        w.add(Stage.A0, sentNanos, arrivalNanos);
    }

    /** 지금 요청을 새로 저장한 주문에 묶는다. 측정 설정이 켜져 있으면 주문별 기록을 만든다. */
    public void bindOrder(long orderId, long accountId, String clientOrderId, String symbolCode) {
        Work w = current.get();
        if (w == null) {
            return;
        }
        w.orderId = orderId;
        if (!props.enabled()) {
            return;
        }
        if (traceCount.incrementAndGet() > props.traceCapacity()) {
            traceCount.decrementAndGet();
            dropped.increment();
            return;
        }
        OrderTrace trace = new OrderTrace(orderId, accountId, clientOrderId, symbolCode);
        traces.put(orderId, trace);
        w.trace = trace;
    }

    /** 요청 작업을 끝낸다. 주문에 묶였으면 접수 구간을 기록한다. */
    public void flushRequest() {
        Work w = current.get();
        current.remove();
        if (w == null || w.orderId < 0) {
            return;
        }
        record(w.stageSums());
        if (w.trace != null) {
            w.trace.addAll(w);
        }
    }

    // ---- 대기열 ----

    /** 대기열에 넣기 직전에 부른다(워커가 먼저 꺼내도 시각이 있도록). */
    public void enqueued(long orderId) {
        enqueuedAt.put(orderId, now());
    }

    /** 대기열에 넣지 못했거나 워커가 처리하지 않고 건너뛴 주문. */
    public void discardQueued(long orderId) {
        enqueuedAt.remove(orderId);
    }

    // ---- 체결(워커) ----

    /**
     * 배치 작업을 끝내고 그 배치에서 처리한 주문들에 기록한다. 모든 주문이 같은 체결 구간 값을 받는다.
     * 대기열 대기는 주문마다 넣은 때부터 작업을 연 때(꺼낸 때)까지다.
     */
    public void flushBatch(List<Long> orderIds) {
        Work w = current.get();
        current.remove();
        if (w == null) {
            return;
        }
        long[] sums = w.stageSums();
        for (long orderId : orderIds) {
            Long queuedAt = enqueuedAt.remove(orderId);
            if (queuedAt != null) {
                timers.get(Stage.B).record(w.startNanos - queuedAt, TimeUnit.NANOSECONDS);
            }
            record(sums);
            OrderTrace trace = traces.get(orderId);
            if (trace != null) {
                trace.batch(orderIds.size(), queuedAt, w);
            }
        }
    }

    // ---- 알림(송신 스레드) ----

    /**
     * 알림 하나를 보낸 뒤 부른다. {@code signaledNanos}가 0이면 신호 없이 보낸 것(구독 직후 재전송, 연결유지)이라 송신 대기를 재지 않는다.
     * 주문별 기록에는 그 주문 계좌로 간 첫 알림만 넣는다.
     */
    public void notificationSent(long orderId, long accountId, long signaledNanos, long drainStartNanos,
                                 long queryStartNanos, long queryEndNanos, long sendStartNanos, long sendEndNanos) {
        if (signaledNanos > 0) {
            timers.get(Stage.D1).record(drainStartNanos - signaledNanos, TimeUnit.NANOSECONDS);
        }
        timers.get(Stage.D2).record(queryEndNanos - queryStartNanos, TimeUnit.NANOSECONDS);
        timers.get(Stage.D3).record(sendEndNanos - sendStartNanos, TimeUnit.NANOSECONDS);
        OrderTrace trace = traces.get(orderId);
        if (trace != null && trace.accountId == accountId) {
            trace.notified(signaledNanos, drainStartNanos, queryStartNanos, queryEndNanos, sendStartNanos, sendEndNanos);
        }
    }

    // ---- 커밋 수 ----

    public void committed(String tx) {
        (T1.equals(tx) ? t1Commits : t2Commits).increment();
    }

    // ---- 내보내기 ----

    /** 주문별 기록을 주문번호, 구간 시작 순으로 쓴다. 시각은 epoch μs. */
    public int exportCsv(Writer out) throws IOException {
        out.write(CSV_HEADER);
        out.write('\n');
        List<OrderTrace> sorted = new ArrayList<>(traces.values());
        sorted.sort(Comparator.comparingLong(t -> t.orderId));
        for (OrderTrace t : sorted) {
            t.writeRows(out, this::epochMicros);
        }
        return sorted.size();
    }

    public String exportCsv() {
        StringWriter out = new StringWriter();
        try {
            exportCsv(out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toString();
    }

    public int traceSize() {
        return traces.size();
    }

    public void clear() {
        traces.clear();
        traceCount.set(0);
    }

    private long epochMicros(long nanos) {
        return baseEpochMicros + Math.floorDiv(nanos - baseNanos, 1_000L);
    }

    private void record(long[] sums) {
        for (Stage s : STAGES) {
            long v = sums[s.ordinal()];
            if (v >= 0) {
                timers.get(s).record(v, TimeUnit.NANOSECONDS);
            }
        }
    }

    /**
     * 구간 목록. 한 구간은 (구간, 시작, 끝, 뺄 시간) 4칸이다. 뺄 시간은 그 구간 안에서 생긴 커넥션 획득 시간이고,
     * 구간 값(net) = 끝 − 시작 − 뺄 시간이다. 시작·끝은 호출 그대로라 커넥션 획득 구간이 안에 겹쳐 있다.
     */
    static class Segments {
        private static final int W = 4;
        long[] segs = new long[64];
        int size;

        void add(Stage stage, long start, long end) {
            add(stage.ordinal(), start, end, 0);
        }

        void add(Stage stage, long start, long end, long excluded) {
            add(stage.ordinal(), start, end, excluded);
        }

        void add(int stage, long start, long end, long excluded) {
            if (size + W > segs.length) {
                segs = Arrays.copyOf(segs, segs.length * 2);
            }
            segs[size++] = stage;
            segs[size++] = start;
            segs[size++] = end;
            segs[size++] = excluded;
        }

        void addAll(Segments other) {
            for (int i = 0; i < other.size; i += W) {
                add((int) other.segs[i], other.segs[i + 1], other.segs[i + 2], other.segs[i + 3]);
            }
        }

        long lastEnd(Stage stage) {
            for (int i = size - W; i >= 0; i -= W) {
                if (segs[i] == stage.ordinal()) {
                    return segs[i + 2];
                }
            }
            return -1;
        }

        /** 구간별 net 합계. 없는 구간은 -1. 음수 구간(다른 서버 시계의 앞단 대기)은 합계에서 뺀다. */
        long[] stageSums() {
            long[] sums = new long[STAGES.length];
            Arrays.fill(sums, -1);
            for (int i = 0; i < size; i += W) {
                long net = segs[i + 2] - segs[i + 1] - segs[i + 3];
                if (net < 0) {
                    continue;
                }
                int s = (int) segs[i];
                sums[s] = Math.max(sums[s], 0) + net;
            }
            return sums;
        }
    }

    /** 한 스레드의 작업. 그 스레드만 쓴다. */
    static final class Work extends Segments {
        final Stage connectionStage;
        final long startNanos;
        long connNanos;
        long orderId = -1;
        OrderTrace trace;

        Work(Stage connectionStage, long startNanos) {
            this.connectionStage = connectionStage;
            this.startNanos = startNanos;
        }
    }

    /** 주문 하나의 구간 기록. 접수·워커·송신 스레드가 차례로 쓰므로 잠그고 쓴다. */
    static final class OrderTrace {
        final long orderId;
        final long accountId;
        final String clientOrderId;
        final String symbolCode;
        private int batchSize;
        private boolean notified;
        private final Segments segments = new Segments();

        OrderTrace(long orderId, long accountId, String clientOrderId, String symbolCode) {
            this.orderId = orderId;
            this.accountId = accountId;
            this.clientOrderId = clientOrderId;
            this.symbolCode = symbolCode;
        }

        synchronized void addAll(Work w) {
            segments.addAll(w);
        }

        synchronized void batch(int batchSize, Long queuedAt, Work w) {
            this.batchSize = batchSize;
            if (queuedAt != null) {
                segments.add(Stage.B, queuedAt, w.startNanos);
            }
            segments.addAll(w);
        }

        synchronized void notified(long signaled, long drainStart, long qStart, long qEnd, long sStart, long sEnd) {
            if (notified) {
                return;
            }
            notified = true;
            if (signaled > 0) {
                segments.add(Stage.D1, signaled, drainStart);
            }
            segments.add(Stage.D2, qStart, qEnd);
            segments.add(Stage.D3, sStart, sEnd);
        }

        /** 구간 시작 순으로 한 줄씩. net_us는 안의 커넥션 획득 시간을 뺀 값이다. */
        synchronized void writeRows(Writer out, LongUnaryOperator toEpochMicros) throws IOException {
            long[] s = segments.segs;
            Integer[] order = new Integer[segments.size / Segments.W];
            for (int i = 0; i < order.length; i++) {
                order[i] = i * Segments.W;
            }
            Arrays.sort(order, Comparator.comparingLong(i -> s[i + 1]));
            String prefix = orderId + "," + accountId + "," + clientOrderId + "," + symbolCode + "," + batchSize + ",";
            for (int i : order) {
                long startUs = toEpochMicros.applyAsLong(s[i + 1]);
                long endUs = toEpochMicros.applyAsLong(s[i + 2]);
                out.write(prefix);
                out.write(STAGES[(int) s[i]].name());
                out.write(',');
                out.write(Long.toString(startUs));
                out.write(',');
                out.write(Long.toString(endUs));
                out.write(',');
                out.write(Long.toString(endUs - startUs - s[i + 3] / 1_000));
                out.write('\n');
            }
        }
    }
}
