"""주문 Saga 전후 비교: 장애 시나리오의 불변식 위반 건수와 응답 시간을 잰다.

사용법
  ./gradlew :market-service:bootJar :product-service:bootJar :payment-service:bootJar
  python3 docs/order-saga/scripts/scenarios.py <결과 이름> <jar를 빌드한 저장소 경로> faults refunds saga kafka approvals orders

  faults     장애 시나리오 5개를 함께 실행하고, 끝나면 모든 이벤트를 한 번 더 전달한다
  refunds    환불 시나리오 3개를 함께 실행하고, 끝나면 모든 이벤트를 한 번 더 전달한다
  saga       재고 예약과 결제가 중간에 실패하는 시나리오 3개를 실행한다. 4단계 이후의 코드에서만 돌아간다
  kafka      Kafka를 1분, 5분 멈췄다가 다시 켠다
  approvals  결제를 동시에 승인하는 동안 승인, 지갑 조회, 주문 생성의 응답을 잰다
  orders     주문 생성의 응답 시간을 잰다

측정할 때마다 전용 MySQL과 Kafka(compose.yml)를 새로 띄우고, 끝나면 지운다. docker와 k6가 필요하다.
환경 변수: JAVA17(Java 17 실행 파일 경로), OBSERVE(위반이 사라지기를 기다리는 시간, 기본 60초)
결과는 docs/order-saga/results/<결과 이름>-<묶음>.json에 저장한다.
"""
import itertools
import json
import os
import re
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from collections import Counter, namedtuple
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from threading import Thread
from urllib.parse import unquote

HERE = Path(__file__).resolve().parent
PRODUCT, MARKET, PAYMENT = "http://127.0.0.1:18082", "http://127.0.0.1:18083", "http://127.0.0.1:18084"
OBSERVE = int(os.environ.get("OBSERVE", 60))
COUNT = 10  # 시나리오마다 주문 수
PRICE = 10_000
Order = namedtuple("Order", "member id number amount")

TOPICS = """member.joined member.modified product.changed settlement.completed payment.completed payment.failed payment.refund.completed
market.order.payment.requested market.order.payment.completed market.order.payment.request.canceled
market.order.before.payment.request.canceled market.order.settlement market.order.stock.changed
market.order.stock.changed.dlq""".split()


# ---------------------------------------------------------------- 가짜 PG

class FakePg(BaseHTTPRequestHandler):
    """토스 대역. 결제 키의 앞부분으로 동작을 정한다.
    slow는 3초(평소 0.3초) 뒤 승인하고, lost는 승인한 뒤, lost-cancel은 처음 취소한 뒤 응답 없이 연결을 끊는다."""
    protocol_version = "HTTP/1.1"
    ledger = {}  # 주문 번호: [승인 금액, 취소 금액]

    def do_GET(self):
        """결제 조회. 승인한 적이 없는 결제는 토스처럼 404로 답한다."""
        _, number = self.payment_key(-1)
        if number not in self.ledger:
            return self.reply({"code": "NOT_FOUND_PAYMENT", "message": "존재하지 않는 결제 정보 입니다."}, 404)
        return self.reply(self.payment(number))

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        if self.path.endswith("/cancel"):
            return self.cancel(*self.payment_key(-2), body["cancelAmount"])
        kind, number = body["paymentKey"].split("/")
        time.sleep(3 if kind == "slow" else 0.3)
        self.ledger[number] = [body["amount"], 0]
        return self.disconnect() if kind == "lost" else self.reply(self.payment(number))

    def cancel(self, kind, number, amount):
        approved, canceled = self.ledger[number]
        if canceled + amount > approved:
            return self.reply({"code": "NOT_CANCELABLE_AMOUNT", "message": "취소 할 수 없는 금액 입니다."}, 403)
        self.ledger[number][1] += amount
        if kind == "lost-cancel" and not canceled:
            return self.disconnect()
        return self.reply({**self.payment(number), "cancels": [{"cancelAmount": amount}]})

    def payment_key(self, index):
        return unquote(self.path.split("/")[index]).split("/")

    def payment(self, number):
        approved, canceled = self.ledger[number]
        return {"status": "DONE" if not canceled else "CANCELED" if canceled == approved else "PARTIAL_CANCELED",
                "orderId": number, "totalAmount": approved, "balanceAmount": approved - canceled}

    def disconnect(self):
        self.close_connection = True

    def reply(self, body, status=200):
        data = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *args):
        pass


class Server(ThreadingHTTPServer):
    request_queue_size = 128

    def handle_error(self, request, client_address):
        if not isinstance(sys.exc_info()[1], ConnectionError):  # 기다리다 먼저 끊은 연결은 정상이다
            super().handle_error(request, client_address)


# ---------------------------------------------------------------- market과 product 사이의 프록시

class ProductProxy(BaseHTTPRequestHandler):
    """재고 예약의 요청이나 응답을 늦춘다. saga 묶음에서만 쓴다. 상품 ID마다 동작을 정한다.
    late-request는 요청을 12초 뒤에 전달하고, late-response는 응답을 2초 뒤에 돌려주고, no-response는 응답하지 않는다."""
    protocol_version = "HTTP/1.1"
    kinds = {}  # 상품 ID: 동작
    answers = []  # (동작, 주문 번호, product가 예약했다고 답했는지)
    working = set()  # 아직 전달하거나 답하고 있는 요청

    def do_POST(self):
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        kind = self.kinds.get(body["items"][0]["productId"]) if self.path.endswith("/reservations") else None
        self.working.add(self)
        try:
            time.sleep(12 if kind == "late-request" else 0)
            status, answer = call("POST", PRODUCT + self.path, body)
            if kind:
                self.answers.append((kind, body["orderNumber"], answer["reserved"]))
            time.sleep({"late-response": 2, "no-response": 10}.get(kind, 0))
        finally:
            self.working.discard(self)
        try:
            FakePg.reply(self, answer, status)
        except OSError:
            self.close_connection = True  # market이 기다리다 먼저 끊었다

    def log_message(self, *args):
        pass


# ---------------------------------------------------------------- 실행 환경

def run(*command, **options):
    return subprocess.run(command, check=True, capture_output=True, text=True, **options).stdout


def compose(*command):
    return run("docker", "compose", "-f", str(HERE / "compose.yml"), *command)


def sql(query):
    out = run("docker", "exec", "-i", "thock-saga-mysql", "mysql", "-uroot", "-N", "-B",
              "--default-character-set=utf8mb4", input=query)
    return [line.split("\t") for line in out.splitlines()]


services = {}


def start_service(name, port, repo, logs, *options):
    # 저장소의 .env를 읽지 않도록 작업 폴더를 따로 쓴다
    env = dict(os.environ, SECURITY_GATEWAY_INTERNAL_SECRET="bench", SECURITY_SERVICE_INTERNAL_SECRET="bench",
               JWT_SECRET_KEY="bench-only-secret-key-which-is-long-enough", TOSS_PAYMENTS_SECRET_KEY="bench")
    launch(name, [
        os.environ.get("JAVA17", "java"), "-Xmx512m", "-jar",
        str(Path(repo).resolve() / f"{name}-service/build/libs/{name}-service-0.0.1-SNAPSHOT.jar"),
        "--spring.profiles.active=local", f"--server.port={port}",
        f"--spring.datasource.url=jdbc:mysql://127.0.0.1:13308/saga_{name}"
        "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Seoul&characterEncoding=UTF-8",
        "--spring.datasource.username=root", "--spring.datasource.password=",
        "--spring.kafka.bootstrap-servers=127.0.0.1:19093",
        "--spring.jpa.show-sql=false", "--logging.level.root=WARN", "--logging.level.com.thock=WARN",
        "--logging.level.org.springframework.cloud.openfeign=WARN", "--logging.level.feign=WARN", *options,
    ], logs, env)


def launch(name, command, logs, env):
    with open(f"{logs}/{name}.log", "a") as log:
        services[name] = subprocess.Popen(command, cwd=logs, env=env, stdout=log, stderr=subprocess.STDOUT)
    services[name].restart = lambda: launch(name, [part.replace("ddl-auto=create", "ddl-auto=validate") for part in command], logs, env)


def start_all(repo, logs, product_url, *payment_options):
    compose("down")
    compose("up", "-d", "--wait")
    sql("CREATE DATABASE saga_market; CREATE DATABASE saga_product; CREATE DATABASE saga_payment; CREATE DATABASE saga_pg;"
        "CREATE TABLE saga_pg.ledger (order_number VARCHAR(50) PRIMARY KEY, approved BIGINT, canceled BIGINT)")
    run("docker", "exec", "thock-saga-kafka", "rpk", "topic", "create", "-p", "1", *TOPICS)
    start_service("product", 18082, repo, logs)
    start_service("payment", 18084, repo, logs, "--custom.payment.toss.baseUrl=http://127.0.0.1:18090", *payment_options)
    # 결제 기한은 그대로 두고 확인 주기만 1초로 줄인다. 기한 초과는 주문의 결제 요청 시각을 과거로 바꿔 만든다
    start_service("market", 18083, repo, logs, "--spring.jpa.hibernate.ddl-auto=create", "--spring.flyway.enabled=false",
                  "--market.metrics.enabled=false", "--market.order.timeout-check-interval-ms=1000",
                  f"--custom.global.productServiceUrl={product_url}", f"--custom.global.paymentServiceUrl={PAYMENT}")
    wait(ready, 120)
    settle()


def ready():
    assert all(service.poll() is None for service in services.values()), "서비스가 종료됐다"
    try:
        return all(call("GET", f"{url}/actuator/health")[0] == 200 for url in (PRODUCT, MARKET, PAYMENT))
    except OSError:
        return False


# ---------------------------------------------------------------- 공통 동작

def wait(condition, seconds):
    deadline = time.monotonic() + seconds
    while not condition():
        assert time.monotonic() < deadline, f"{seconds}초 안에 끝나지 않았다"
        time.sleep(0.5)


def each(function, items):
    with ThreadPoolExecutor(max(len(items), 1)) as pool:
        return list(pool.map(function, items))


def call(method, url, body=None, member=None):
    headers = {"Content-Type": "application/json", "X-Internal-Auth": "bench"}
    if member:
        headers.update({"X-Gateway-Auth": "bench", "X-Member-Id": str(member), "X-Member-Role": "USER",
                        "X-Member-State": "ACTIVE", "X-Idempotency-Key": f"saga-{member}"})
    request = urllib.request.Request(url, method=method, headers=headers,
                                     data=None if body is None else json.dumps(body).encode())
    try:
        with urllib.request.urlopen(request, timeout=150) as response:
            return response.status, json.loads(response.read() or b"null")
    except urllib.error.HTTPError as error:
        return error.code, json.loads(error.read() or b"null")


def seed(first, count=COUNT, stock=1_000_000, products=1, balance=0):
    """회원, 장바구니, 장바구니 상품, 지갑의 ID를 모두 first부터 같은 번호로 넣는다. 상품 ID도 first부터 시작한다."""
    def ids(size):
        return f"WITH RECURSIVE s(n) AS (SELECT {first} UNION ALL SELECT n + 1 FROM s WHERE n < {first + size - 1})"
    member = "(id, email, name, role, state) {} SELECT n, CONCAT('m', n, '@test.local'), 'm', 'USER', 'ACTIVE' FROM s".format(ids(count))
    sql(f"""SET SESSION cte_max_recursion_depth = 100000;
        INSERT INTO saga_market.market_members {member};
        INSERT INTO saga_payment.payment_members {member};
        INSERT INTO saga_payment.payment_wallets (id, holder_id, balance, revenue, version) {ids(count)} SELECT n, n, {balance}, 0, 0 FROM s;
        INSERT INTO saga_market.market_carts (id, buyer_id, items_count) {ids(count)} SELECT n, n, 1 FROM s;
        INSERT INTO saga_market.market_cart_items (id, cart_id, product_id, quantity)
            {ids(count)} SELECT n, n, {first} + (n - {first}) % {products}, 1 FROM s;
        INSERT INTO saga_product.products (id, name, category, price, sale_price, stock, reserved_stock, seller_id, state)
            {ids(products)} SELECT n, '키보드', 'KEYBOARD', {PRICE}, {PRICE}, {stock}, 0, 1, 'ON_SALE' FROM s""")


def give_coupons(first):
    sql(f"""INSERT INTO saga_market.market_coupons (id, code, name, discount_type, discount_value, minimum_order_amount,
            total_quantity, issued_quantity, starts_at, expires_at, active, version)
            VALUES ({first}, 'SAGA-{first}', '쿠폰', 'FIXED', 1000, 0, 100, {COUNT}, NOW() - INTERVAL 1 DAY, NOW() + INTERVAL 1 DAY, 1, 0);
        INSERT INTO saga_market.market_member_coupons (id, member_id, coupon_id, status, version)
            SELECT id, id, {first}, 'AVAILABLE', 0 FROM saga_market.market_members WHERE id BETWEEN {first} AND {first + COUNT - 1}""")


def create_order(member, coupon=None, cart_items=None):
    return call("POST", f"{MARKET}/api/v1/orders", {
        "cartItemIds": cart_items or [member], "zipCode": "06234", "baseAddress": "서울시 강남구", "detailAddress": "101호",
        **({"couponId": coupon} if coupon else {})}, member)


def place(first, count=COUNT, coupon=None, cart_items=lambda member: [member]):
    """회원마다 주문을 하나씩 동시에 만들고, payment에 결제 건이 생길 때까지 기다린다."""
    def create(member):
        status, order = create_order(member, coupon, cart_items(member))
        return Order(member, order["orderId"], order["orderNumber"], order["pgAmount"]) if status == 201 else f"{status} {order['code']}"

    results = each(create, range(first, first + count))
    orders = [result for result in results if isinstance(result, Order)]
    assert orders, results
    numbers = ",".join(f"'{order.number}'" for order in orders)
    wait(lambda: int(sql(f"SELECT COUNT(*) FROM saga_payment.payment_payments WHERE order_id IN ({numbers})")[0][0]) == len(orders), 60)
    return orders, {"주문 응답": Counter("201" if isinstance(result, Order) else result for result in results)}


def pay(orders, kind="ok"):
    """결제 승인을 동시에 요청하고 사용자가 받은 응답을 센다."""
    def confirm(order):
        status, body = call("POST", f"{PAYMENT}/api/v1/payments/confirm/toss",
                            {"paymentKey": f"{kind}/{order.number}", "orderId": order.number, "amount": order.amount})
        return str(status) if status == 200 else f"{status} {(body or {}).get('code')}"
    return {"결제 응답": Counter(each(confirm, orders))}


def expire(first):
    sql(f"""UPDATE saga_market.market_orders SET request_payment_date = request_payment_date - INTERVAL 40 MINUTE
        WHERE buyer_id BETWEEN {first} AND {first + COUNT - 1}""")


def violations(first, balance=0):
    ledger = ",".join(f"('{number}', {approved}, {canceled})" for number, (approved, canceled) in list(FakePg.ledger.items()))
    save = f"REPLACE INTO saga_pg.ledger VALUES {ledger};" if ledger else ""
    rows = sql(f"{save} SET @from = {first}, @to = {first + COUNT - 1}, @balance = {balance}; {(HERE / 'invariants.sql').read_text()}")
    return {name: int(count) for name, count in rows if int(count)}


def observe(first, balance=0):
    """위반이 모두 사라질 때까지 지켜본다. OBSERVE초 안에 사라지지 않으면 남은 위반을 기록한다."""
    started = time.monotonic()
    while True:
        left, elapsed = violations(first, balance), time.monotonic() - started
        if not left or elapsed > OBSERVE:
            return {"위반": left, "회복까지(초)": None if left else round(elapsed, 1)}
        time.sleep(1)


def unsent():
    return {topic: int(count) for topic, count in sql("""SELECT topic, COUNT(*) FROM (
        SELECT topic, status FROM saga_market.outbox_event UNION ALL SELECT topic, status FROM saga_payment.outbox_event) e
        WHERE status <> 'SENT' GROUP BY topic""")}


def settle():
    """서비스가 모두 토픽을 구독하고, 발행하거나 처리할 이벤트가 남지 않을 때까지 기다린다."""
    def idle():
        groups = run("docker", "exec", "thock-saga-kafka", "rpk", "group", "describe",
                     "market-service", "payment-service", "product-service")
        subscribed = re.findall(r"STATE\s+(\w+)", groups) == ["Stable"] * 3
        return subscribed and not unsent() and set(re.findall(r"TOTAL-LAG\s+(\d+)", groups)) == {"0"}
    # 처리하지 못하는 이벤트는 하나에 5초씩 다시 시도한 뒤 버려진다
    wait(lambda: idle() and not time.sleep(2) and idle(), 300)


# ---------------------------------------------------------------- 장애 시나리오

def stock_race(first):
    """재고 1개인 상품을 10명이 동시에 주문하고 모두 결제한다."""
    seed(first, stock=1)
    orders, result = place(first)
    return {**result, **pay(orders), **observe(first)}


def unpaid(first):
    """쿠폰을 쓴 주문을 결제하지 않고 기한을 넘긴다."""
    seed(first)
    give_coupons(first)
    _, result = place(first, coupon=first)
    expire(first)
    return {**result, **observe(first)}


def lost_response(first):
    """PG가 승인했지만 응답이 오지 않는다. 그대로 회복하지 못하면 결제 기한까지 넘긴다."""
    seed(first)
    orders, result = place(first)
    result |= pay(orders, "lost") | observe(first)
    if result["위반"]:
        expire(first)
        result["기한이 지난 뒤"] = observe(first)
    return result


def late_approval(first):
    """PG 승인을 기다리는 동안(3초) 결제 기한이 지나 주문이 취소된다."""
    seed(first)
    orders, result = place(first)
    with ThreadPoolExecutor(1) as pool:
        paying = pool.submit(pay, orders, "slow")
        time.sleep(0.5)
        expire(first)
        result |= paying.result()
    return {**result, **observe(first)}


def refund(first):
    """결제가 끝난 주문을 전액 취소한다."""
    seed(first)
    return refund_paid(first, *place(first))


def refund_mixed(first):
    """예치금 3,000원과 카드 7,000원으로 결제한 주문을 전액 취소한다."""
    seed(first, balance=3_000)
    return refund_paid(first, *place(first), balance=3_000)


def refund_lost_response(first):
    """상품 두 개 중 하나를 취소한다. PG가 취소했지만 응답이 오지 않는다."""
    return refund_paid(first, *place_two_items(first), kind="lost-cancel", items=1)


def refund_one_by_one(first):
    """가격이 같은 상품 두 개를 하나씩 취소한다."""
    return refund_paid(first, *place_two_items(first), items=2)


def place_two_items(first):
    seed(first, products=2)
    sql(f"""INSERT INTO saga_market.market_cart_items (id, cart_id, product_id, quantity)
        SELECT id + 500, cart_id, {2 * first + 1} - product_id, 1 FROM saga_market.market_cart_items
        WHERE id BETWEEN {first} AND {first + COUNT - 1}""")
    return place(first, cart_items=lambda member: [member, member + 500])


def refund_paid(first, orders, result, kind="ok", items=None, balance=0):
    """주문을 결제하고 취소한다. items가 있으면 전액 취소하지 않고, 주문마다 상품을 그 수만큼 하나씩 취소한다."""
    def cancel(order):
        url, reason = f"{MARKET}/api/v1/orders/{order.id}", {"cancelReasonType": "CHANGE_OF_MIND"}
        if items is None:
            return [call("POST", f"{url}/cancel", reason, order.member)[0]]
        rows = sql(f"SELECT id FROM saga_market.market_order_items WHERE order_id = {order.id} ORDER BY id LIMIT {items}")
        return [call("POST", f"{url}/items/cancel", {"orderItemIds": [int(item)], **reason}, order.member)[0] for item, in rows]

    def wallets():
        return int(sql(f"SELECT SUM(balance) FROM saga_payment.payment_wallets WHERE holder_id BETWEEN {first} AND {first + COUNT - 1}")[0][0])

    result |= pay(orders, kind)
    # 결제 완료 이벤트가 처리될 때까지 기다린다. 처리하지 못하는 이벤트가 같은 토픽에 있으면 그만큼 늦어진다
    wait(lambda: sql(f"""SELECT COUNT(*) FROM saga_market.market_orders WHERE state = 'PENDING_PAYMENT'
        AND buyer_id BETWEEN {first} AND {first + COUNT - 1}""") == [["0"]], 120)
    before = wallets()
    result["취소 응답"] = Counter(str(status) for statuses in each(cancel, orders) for status in statuses)
    result |= observe(first, balance)
    result["주문마다 돌려받은 돈"] = {"카드": sum(FakePg.ledger[order.number][1] for order in orders) / COUNT,
                             "예치금": (wallets() - before) / COUNT}
    return result


def redeliver():
    """지금까지 발행한 이벤트를 모두 한 번 더 보낸다. 발행 직후 서버가 죽어 SENT로 바꾸지 못한 상황과 같다."""
    def state():
        return {tuple(row) for row in sql("""
            SELECT '주문', order_number, state FROM saga_market.market_orders
            UNION ALL SELECT '쿠폰', id, status FROM saga_market.market_member_coupons
            UNION ALL SELECT '결제', order_id, CONCAT(status, ' ', refunded_amount) FROM saga_payment.payment_payments
            UNION ALL SELECT '지갑', id, balance FROM saga_payment.payment_wallets
            UNION ALL SELECT '상품', id, CONCAT(stock, ' ', reserved_stock) FROM saga_product.products""")
                } | {("PG", number, str(amounts)) for number, amounts in FakePg.ledger.items()}
    settle()
    before = state()
    count = sum(int(sql(f"UPDATE saga_{name}.outbox_event SET status = 'PENDING' WHERE status = 'SENT'; SELECT ROW_COUNT()")[0][0])
                for name in ("market", "payment"))
    settle()
    result = {"다시 보낸 이벤트": count}
    if sql("SHOW TABLES IN saga_product LIKE 'product_stock_reservations'"):
        reservations = {}
        for number, product, quantity in sql("SELECT order_number, product_id, quantity FROM saga_product.product_stock_reservations"):
            reservations.setdefault(number, []).append({"productId": int(product), "quantity": int(quantity)})
        statuses = each(lambda item: call("POST", f"{PRODUCT}/api/v1/products/internal/reservations",
                                          {"orderNumber": item[0], "items": item[1]})[0], reservations.items())
        assert set(statuses) == {200}, Counter(statuses)
        result["다시 보낸 예약 요청"] = len(statuses)
    return {**result, "달라진 값": len(before ^ state())}


def slow_reservation(first):
    """재고 예약의 응답이 늦어, market이 결과를 모르는 채 주문을 취소한다. 5건은 요청 자체가 재고 해제보다 늦게 도착한다."""
    seed(first, products=COUNT)
    give_coupons(first)
    ProductProxy.kinds.update({first + index: "late-request" if index % 2 else "late-response" for index in range(COUNT)})
    result = {"주문 응답": Counter(f"{status} {body['code']}" for status, body in
                              each(lambda member: create_order(member, first), range(first, first + COUNT)))}
    wait(lambda: not ProductProxy.working, 60)
    settle()
    for kind, name in (("late-response", "응답이 늦은 5건"), ("late-request", "요청이 늦은 5건")):
        result[f"{name}에 product가 한 답"] = Counter("예약함" if reserved else "취소된 주문이라 거절"
                                             for answered, _, reserved in ProductProxy.answers if answered == kind)
    return {**result, "끝난 뒤": footprint(first), **observe(first)}


def wallet_failure(first):
    """예치금으로 주문했지만 탈퇴한 회원이라 출금하지 못한다."""
    seed(first, balance=PRICE)
    give_coupons(first)
    sql(f"UPDATE saga_payment.payment_members SET state = 'WITHDRAWN' WHERE id BETWEEN {first} AND {first + COUNT - 1}")
    _, result = place(first, coupon=first)
    wait(lambda: not unfinished(first), 60)
    settle()
    return {**result, "끝난 뒤": footprint(first), **observe(first, PRICE)}


def market_crash(first):
    """재고를 예약한 직후, 응답을 받기 전에 market을 강제로 종료하고 다시 켠다."""
    seed(first)
    give_coupons(first)
    ProductProxy.kinds[first] = "no-response"

    def create(member):
        try:
            return str(create_order(member, first)[0])
        except OSError:
            return "연결 끊김"

    with ThreadPoolExecutor(COUNT) as pool:
        creating = [pool.submit(create, member) for member in range(first, first + COUNT)]
        while len({number for kind, number, _ in ProductProxy.answers if kind == "no-response"}) < COUNT:
            time.sleep(0.05)
        services["market"].kill()
        killed = time.monotonic()
        result = {"주문 응답": Counter(job.result() for job in creating), "강제 종료한 뒤": footprint(first)}
    ProductProxy.kinds.clear()
    services["market"].restart()
    wait(ready, 120)
    wait(lambda: not unfinished(first), 180)
    result["강제 종료부터 모두 취소되기까지(초)"] = round(time.monotonic() - killed, 1)
    settle()
    return {**result, "끝난 뒤": footprint(first), **observe(first)}


def unfinished(first):
    return int(sql(f"""SELECT COUNT(*) FROM saga_market.market_orders WHERE state IN ('PENDING_STOCK', 'PENDING_PAYMENT')
        AND buyer_id BETWEEN {first} AND {first + COUNT - 1}""")[0][0])


def footprint(first):
    """주문 상태와, 주문이 붙잡고 있는 재고와 쿠폰"""
    last = first + COUNT - 1
    return {"주문": {state: int(count) for state, count in sql(
                f"SELECT state, COUNT(*) FROM saga_market.market_orders WHERE buyer_id BETWEEN {first} AND {last} GROUP BY state")},
            "예약된 재고": int(sql(f"SELECT SUM(reserved_stock) FROM saga_product.products WHERE id BETWEEN {first} AND {last}")[0][0]),
            "사용된 쿠폰": int(sql(f"""SELECT COUNT(*) FROM saga_market.market_member_coupons
                WHERE status = 'USED' AND member_id BETWEEN {first} AND {last}""")[0][0])}


def together(*scenarios):
    results = each(lambda item: item[1](1000 * (item[0] + 1) + 1), list(enumerate(scenarios)))
    return {scenario.__name__: result for scenario, result in zip(scenarios, results)}


def refunds():
    report = together(refund_mixed, refund_lost_response, refund_one_by_one)
    report["redeliver"] = redeliver()
    return report


def faults():
    report = together(stock_race, unpaid, lost_response, late_approval, refund)
    dlq = run("docker", "exec", "thock-saga-kafka", "rpk", "topic", "describe", "market.order.stock.changed.dlq", "-p")
    report["DLQ에 남은 이벤트"] = int(dlq.split("\n")[1].split()[-1])
    report["redeliver"] = redeliver()
    return report


def saga():
    report = together(slow_reservation, wallet_failure)
    report["market_crash"] = market_crash(3001)
    report["redeliver"] = redeliver()
    return report


def kafka():
    """결제 2건이 진행되는 동안 Kafka가 멈춘다."""
    report = {}
    for index, seconds in enumerate((60, 300)):
        first = 1000 * (index + 1) + 1
        seed(first)
        orders, result = place(first, count=2)
        settle()
        compose("stop", "kafka")
        stopped = time.monotonic()
        result |= pay(orders)
        time.sleep(seconds - (time.monotonic() - stopped))
        compose("start", "kafka")
        result["Kafka를 켤 때 발행하지 못한 이벤트"] = unsent()
        result |= observe(first)
        result["끝까지 발행하지 못한 이벤트"] = unsent()
        report[f"{seconds}초 중지"] = result
    return report


# ---------------------------------------------------------------- 응답 시간

def percentile(values, ratio):
    return round(sorted(values)[min(int(len(values) * ratio), len(values) - 1)], 1)


def concurrent_approvals(numbers, buyers, kind="ok"):
    """결제 승인을 한꺼번에 요청한다. 모두 끝날 때까지(최소 5초) 다른 10명은 지갑을 계속 조회하고, 5명은 주문을 만든다."""
    def timed(request, *args):
        started = time.perf_counter()
        status, _ = request(*args)
        return str(status), 1000 * (time.perf_counter() - started)

    def approve(number):
        return timed(call, "POST", f"{PAYMENT}/api/v1/payments/confirm/toss",
                     {"paymentKey": f"{kind}/{number}", "orderId": number, "amount": PRICE})

    def read(index):
        samples = []
        while time.monotonic() < earliest or not all(job.done() for job in approving):
            samples.append(timed(call, "GET", f"{PAYMENT}/api/v1/payments/internal/wallets/{100_001 + index}"))
            time.sleep(0.05)
        return samples

    def summary(samples):
        times = [elapsed for _, elapsed in samples]
        return {"요청": len(samples), "응답": Counter(status for status, _ in samples),
                "p50(ms)": percentile(times, .5), "p95(ms)": percentile(times, .95), "최대(ms)": percentile(times, 1)}

    with ThreadPoolExecutor(len(numbers) + 10) as pool:
        approving = [pool.submit(approve, number) for number in numbers]
        earliest = time.monotonic() + 5
        reading = [pool.submit(read, index) for index in range(10)]
        time.sleep(1)
        result = {"주문 생성": summary(each(lambda member: timed(create_order, member), buyers)),
                  "지갑 조회": summary([sample for job in reading for sample in job.result()])}
        if numbers:
            result["승인"] = summary([job.result() for job in approving])
            quoted = ",".join(f"'{number}'" for number in numbers)
            result["저장된 결제 로그"] = int(sql(f"SELECT COUNT(*) FROM saga_payment.payment_payment_logs WHERE order_id IN ({quoted})")[0][0])
        return result


def order_creation(offset, seconds):
    out = f"{tempfile.mkdtemp()}/k6.json"
    run("k6", "run", "-q", "-e", f"OFFSET={offset}", "-e", "VUS=20", "-e", f"DURATION={seconds}s", "-e", f"OUT={out}",
        str(HERE.parents[1] / "connection-pool/scripts/order-create.js"))
    result = json.loads(Path(out).read_text())
    assert result["ok"] and not result["s503"] + result["other"], result
    return {"주문": result["ok"], "p50(ms)": round(result["okMedMs"], 1), "p95(ms)": round(result["okP95Ms"], 1)}


def approvals():
    seed(100_001, 200)
    sql("""INSERT INTO saga_payment.payment_payments (order_id, amount, pg_amount, status, payment_key, refunded_amount, version, buyer_id)
        SELECT CONCAT('PAY-', id), 10000, 10000, 'REQUESTED', '', 0, 0, id FROM saga_payment.payment_members WHERE id >= 100101""")
    numbers, buyers = (f"PAY-{number}" for number in itertools.count(100_101)), itertools.count(100_011)

    def measure(count, kind="ok"):
        return concurrent_approvals(list(itertools.islice(numbers, count)), list(itertools.islice(buyers, 5)), kind)

    for _ in range(4):
        measure(5)  # 예열
    return {"승인 없음": measure(0), "동시 승인 5건": measure(5), "동시 승인 10건": measure(10),
            "동시 승인 10건, PG 3초 지연": measure(10, "slow")}


def orders():
    """20명이 쉬지 않고 주문을 만든다. 예열한 뒤 두 조건을 번갈아 세 번씩 잰다."""
    size = 20_000
    cases = {"상품 1000개에 나눠 주문": (200_001, 1000), "상품 1개에 몰아서 주문": (400_001, 1)}
    for first, products in cases.values():
        seed(first, 4 * size, products=products)
        order_creation(first - 1, 30)
    report = {name: [] for name in cases}
    for turn in (1, 2, 3):
        for name, (first, _) in cases.items():
            report[name].append(order_creation(first - 1 + size * turn, 10))
    return report


if __name__ == "__main__":
    name, repo, groups = sys.argv[1], sys.argv[2], sys.argv[3:]
    for port, handler in ((18090, FakePg), (18091, ProductProxy)):
        Thread(target=Server(("127.0.0.1", port), handler).serve_forever, daemon=True).start()
    for group in groups:
        logs = tempfile.mkdtemp(prefix=f"saga-{name}-{group}-")
        print(f"[{group}] 로그: {logs}", flush=True)
        try:
            # 장애 시나리오는 정합성만 보려고 커넥션 풀을 넉넉히 준다. 풀 고갈은 approvals에서 기본값(10개)으로 따로 잰다
            start_all(repo, logs, "http://127.0.0.1:18091" if group == "saga" else PRODUCT,
                      *(["--spring.datasource.hikari.maximum-pool-size=50"] if group in ("faults", "refunds", "saga") else []))
            report = {"faults": faults, "refunds": refunds, "saga": saga, "kafka": kafka, "approvals": approvals, "orders": orders}[group]()
        finally:
            for service in services.values():
                service.terminate()
            for service in services.values():
                service.wait(30)
            compose("down")
        output = HERE.parent / "results" / f"{name}-{group}.json"
        output.parent.mkdir(exist_ok=True)
        output.write_text(json.dumps(report, ensure_ascii=False, indent=1) + "\n")
        print(json.dumps(report, ensure_ascii=False, indent=1), flush=True)
