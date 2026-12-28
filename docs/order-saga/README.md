# 주문 Saga 적용 기록

설계와 작업 계획은 [order-saga-plan.md](../order-saga-plan.md)에 있다. 여기에는 단계마다 무엇을 바꿨고 어떻게 확인했는지를 남긴다.

| 단계 | 내용 | 기록 | 이슈 |
|---|---|---|---|
| 0 | 문제 재현과 개선 전 기준선 | [0-baseline.md](0-baseline.md) | #48 |
| 1 | payment: 승인 | [1-payment-approval.md](1-payment-approval.md) | #50 |
| 1 | payment: 환불 | [1-payment-refund.md](1-payment-refund.md) | #52 |
| 3 | product: 주문별 재고 예약 | [3-stock-reservation.md](3-stock-reservation.md) | #54 |
| 4 | market: 주문 흐름 전환. **이 단계에서 Saga가 적용됐다** | [4-order-saga.md](4-order-saga.md) | #55 |
| 2 | common: 이벤트 유실 방지. Saga를 먼저 적용하려고 뒤로 옮겼다 | 예정 | |
| 5 | 같은 조건으로 다시 측정 | 예정 | |

## 측정 도구

| 파일 | 용도 |
|---|---|
| [scripts/scenarios.py](scripts/scenarios.py) | 세 서비스를 전용 MySQL, Kafka, 가짜 PG에 붙여 실행하고 장애를 일으킨다. 실행 방법은 파일 첫머리에 있다 |
| [scripts/invariants.sql](scripts/invariants.sql) | 시나리오가 끝난 뒤 지켜져야 할 조건과 위반 건수 |
| [scripts/toss_retry_check.py](scripts/toss_retry_check.py) | 토스 테스트 환경에서 결제에 실패한 주문 번호로 다시 결제할 수 있는지 확인한다 |
| [results/](results) | 측정 원본. `before-*`는 개선 전 결과고, 그 밖에는 이름 앞의 번호가 단계다 |
