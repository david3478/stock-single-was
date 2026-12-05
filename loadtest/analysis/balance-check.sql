-- 잔고 정확성 점검(측정용 seed 기준: 계좌 2,000개 × 현금 1억 원, 종목마다 계좌당 1,000주). 측정이 끝나고 RECEIVED가 0일 때 실행한다.
-- 모든 열이 0이어야 한다. 하나라도 0이 아니면 이중 체결·이중 정산·예약 누수가 있다는 뜻이다(qas4/db-check.sql과 같은 불변식).
-- 사전 매도는 SQL로 넣지만 보유의 예약 수량을 함께 맞추므로(pre-sells.sql) 불변식은 그대로 성립한다.
SELECT
  (SELECT COUNT(*) FROM orders WHERE status = 'RECEIVED') AS still_received,
  -- 현금 총량: 체결은 계좌 사이에서 현금을 옮길 뿐이다
  (SELECT SUM(cash_balance + reserved_cash) - 2000 * 100000000 FROM accounts) AS cash_total_diff,
  -- 종목별 보유 총량
  (SELECT COUNT(*) FROM (SELECT symbol_code FROM holdings GROUP BY symbol_code
                         HAVING SUM(quantity) <> 2000 * 1000) x) AS holding_total_bad_symbols,
  -- 예약 현금 = 대기 중인 매수의 남은 수량 × 지정가
  (SELECT COUNT(*) FROM accounts a
     LEFT JOIN (SELECT account_id, SUM(remaining * limit_price) AS need FROM orders
                WHERE side = 'BUY' AND status IN ('RECEIVED', 'OPEN', 'PARTIALLY_FILLED') GROUP BY account_id) o
       ON o.account_id = a.id
     WHERE a.reserved_cash <> COALESCE(o.need, 0)) AS reserved_cash_bad_accounts,
  -- 예약 수량 = 대기 중인 매도의 남은 수량
  (SELECT COUNT(*) FROM holdings h
     LEFT JOIN (SELECT account_id, symbol_code, SUM(remaining) AS need FROM orders
                WHERE side = 'SELL' AND status IN ('RECEIVED', 'OPEN', 'PARTIALLY_FILLED') GROUP BY account_id, symbol_code) o
       ON o.account_id = h.account_id AND o.symbol_code = h.symbol_code
     WHERE h.reserved_quantity <> COALESCE(o.need, 0)) AS reserved_qty_bad_holdings,
  -- 주문별 체결 수량 = 주문 수량 − 남은 수량
  (SELECT COUNT(*) FROM orders o
     LEFT JOIN (SELECT order_id, SUM(quantity) AS filled FROM (
                  SELECT buy_order_id AS order_id, quantity FROM trades
                  UNION ALL SELECT sell_order_id, quantity FROM trades) x GROUP BY order_id) t
       ON t.order_id = o.id
     WHERE (o.qty - o.remaining) <> COALESCE(t.filled, 0)) AS filled_bad_orders;
