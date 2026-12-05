package com.example.stocksinglewas.matching.service;

import java.util.List;
import java.util.TreeSet;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.example.stocksinglewas.global.measure.OrderStageRecorder;
import com.example.stocksinglewas.global.measure.Stage;
import com.example.stocksinglewas.notification.service.NotificationWriter;
import com.example.stocksinglewas.account.service.AccountService;
import com.example.stocksinglewas.order.dao.OrderDao;
import com.example.stocksinglewas.matching.dao.TradeDao;
import com.example.stocksinglewas.order.entity.OrderStatus;
import com.example.stocksinglewas.matching.engine.CounterpartyChange;
import com.example.stocksinglewas.matching.engine.Fill;
import com.example.stocksinglewas.matching.engine.IncomingOrder;
import com.example.stocksinglewas.matching.engine.MatchPlan;

/**
 * 체결확정Service. 종목 워커가 만든 체결 계획 하나를 T2 한 번으로 DB에 확정한다.
 *
 * <ol>
 *   <li>관련 계좌를 ID 오름차순으로 잠근다.</li>
 *   <li>입력 주문을 RECEIVED 조건으로 갱신하고 처리순번을 부여한다. 이미 처리됐으면 아무것도 하지 않는다.</li>
 *   <li>상대 주문을 예상 잔량 조건으로 갱신한다. 다르면 메모리와 DB가 어긋난 것이므로 전체 롤백.</li>
 *   <li>체결마다 체결 저장, 양쪽 정산, 양쪽 알림 저장. 체결이 없으면 대기 등록 알림.</li>
 * </ol>
 *
 * 한 건 확정({@link #confirm}): 워커는 정상 반환한 뒤에만 계획을 호가창에 반영한다(ADR 0007).
 * 배치 확정({@link #confirmBatch}): 워커가 먼저 반영하고, 실패하면 되돌린다(ADR 0016).
 * 워커와 다른 클래스여야 Spring 트랜잭션 프록시가 적용된다.
 * 구간 측정(ADR 0017): 계좌 잠금 C2a, 기록 C2b. 커밋(C2c)은 프록시 바깥이라 워커가 잰다.
 */
@Service
public class MatchConfirmService {

    private final AccountService accounts;
    private final OrderDao orders;
    private final TradeDao trades;
    private final NotificationWriter notifications;
    private final OrderStageRecorder recorder;

    public MatchConfirmService(AccountService accounts, OrderDao orders, TradeDao trades,
                               NotificationWriter notifications, OrderStageRecorder recorder) {
        this.recorder = recorder;
        this.accounts = accounts;
        this.orders = orders;
        this.trades = trades;
        this.notifications = notifications;
    }

    /** 확정. 입력 주문이 이미 처리된 상태(중복 전달)면 false. */
    @Transactional
    public boolean confirm(String symbolCode, MatchPlan plan) {
        recorder.time(Stage.C2A, () -> accounts.lockForMatching(plan.accountIds()));
        return recorder.time(Stage.C2B, () -> write(symbolCode, plan));
    }

    /**
     * 배치 확정(ADR 0016). 워커가 차례로 만들어 호가창에 반영한 계획들을 T2 한 번으로 확정한다.
     * 배치 전체의 관련 계좌를 시작할 때 ID 오름차순으로 한 번에 잠그고(ADR 0003·0009), 계획 순서대로 기록한다.
     * 뒤 계획은 앞 계획의 결과(줄어든 상대 잔량, 대기 등록된 입력 주문)를 전제로 만들어졌으므로 순서를 바꾸면 안 된다.
     * 하나라도 이미 처리됐거나 상대가 어긋나면 예외로 배치 전체를 롤백한다. 워커는 호가창을 되돌리고 한 건씩 다시 처리한다.
     */
    @Transactional
    public void confirmBatch(String symbolCode, List<MatchPlan> plans) {
        TreeSet<Long> accountIds = new TreeSet<>();
        plans.forEach(plan -> accountIds.addAll(plan.accountIds()));
        recorder.time(Stage.C2A, () -> accounts.lockForMatching(List.copyOf(accountIds)));

        recorder.time(Stage.C2B, () -> {
            for (MatchPlan plan : plans) {
                if (!write(symbolCode, plan)) {
                    throw new IllegalStateException("order " + plan.incoming().orderId()
                            + " was already processed; rolling back the batch");
                }
            }
        });
    }

    /** 잠금을 잡은 뒤 계획 하나를 기록한다. 입력 주문이 이미 처리됐으면 false. */
    private boolean write(String symbolCode, MatchPlan plan) {
        IncomingOrder in = plan.incoming();
        if (!orders.markProcessed(in.orderId(), plan.seq(),
                statusOf(in.quantity(), plan.incomingRemaining()), plan.incomingRemaining())) {
            return false;
        }
        for (CounterpartyChange c : plan.counterparties()) {
            OrderStatus status = c.filled() ? OrderStatus.FILLED : OrderStatus.PARTIALLY_FILLED;
            if (!orders.updateResting(c.before().orderId(), c.before().remaining(), c.remainingAfter(), status)) {
                throw new IllegalStateException("resting order " + c.before().orderId() + " differs from book");
            }
        }

        List<Fill> fills = plan.fills();
        if (fills.isEmpty()) {
            notifications.recordOpen(in.accountId(), in.orderId(), in.quantity());
            return true;
        }
        int incomingRemaining = in.quantity();
        for (int i = 0; i < fills.size(); i++) {
            Fill fill = fills.get(i);
            CounterpartyChange counterparty = plan.counterparties().get(i);
            long tradeId = trades.insert(fill);
            accounts.settle(symbolCode, fill);

            incomingRemaining -= fill.quantity();
            notifications.recordFill(in.accountId(), in.orderId(), tradeId, fill,
                    statusOf(in.quantity(), incomingRemaining), incomingRemaining);
            notifications.recordFill(counterparty.before().accountId(), counterparty.before().orderId(), tradeId, fill,
                    counterparty.filled() ? OrderStatus.FILLED : OrderStatus.PARTIALLY_FILLED,
                    counterparty.remainingAfter());
        }
        return true;
    }

    private static OrderStatus statusOf(int quantity, int remaining) {
        if (remaining == quantity) {
            return OrderStatus.OPEN;
        }
        return remaining == 0 ? OrderStatus.FILLED : OrderStatus.PARTIALLY_FILLED;
    }
}
