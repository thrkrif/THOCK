"""토스 테스트 환경 확인: 결제가 실패한 주문 번호로 다시 결제할 수 있는가.

실행
  python3 docs/order-saga/scripts/toss_retry_check.py [header|aborted]
  브라우저에서 http://localhost:18095 를 열고 버튼을 차례로 누른다. 모든 단계가 끝나면 스스로 종료한다.

  header   테스트 헤더로 승인을 거절시킨 뒤 다시 결제한다 (기본값). 응답만 거절이고 결제 상태는 바뀌지 않는다
  aborted  결제 자체를 두 가지 방법으로 실패시켜 상태가 ABORTED(승인 실패)가 되는지 보고, 다시 결제한다

키는 TOSS_CLIENT_KEY, TOSS_SECRET_KEY 환경 변수에서 읽고, 없으면 물어본다. 화면과 로그에는 남기지 않는다.
테스트 키(test_)가 아니면 실행하지 않는다.
"""
import base64
import getpass
import html
import json
import os
import sys
import urllib.error
import urllib.parse
import urllib.request
import uuid
from collections import namedtuple
from http.server import BaseHTTPRequestHandler, HTTPServer

PORT = 18095
AMOUNT = 1000
TEST_CODE = "INVALID_CARD_EXPIRATION"
API = os.environ.get("TOSS_API_BASE", "https://api.tosspayments.com")

# order: 몇 번째 주문 번호를 쓰는가, auth: 결제창 인증 결과, confirm: 승인 요청 방법, retry: 확인하려는 재결제인가
Step = namedtuple("Step", "title order auth confirm retry", defaults=("FORCE_SUCCESS", "정상", False))
PLANS = {
    "header": [
        Step("1. 승인 거절 만들기", 0, confirm="테스트 헤더"),
        Step("2. 같은 주문 번호로 다시 결제", 0, retry=True),
        Step("3. 승인된 주문 번호로 한 번 더 (대조군)", 0),
    ],
    "aborted": [
        Step("1. 결제창에서 실패시키기", 0, auth="FORCE_FAIL"),
        Step("2. 1번 주문 번호로 다시 결제", 0, retry=True),
        Step("3. 금액을 틀리게 승인 요청 (새 주문 번호)", 1, confirm="틀린 금액"),
        Step("4. 3번 주문 번호로 다시 결제", 1, retry=True),
    ],
}
STEPS = PLANS.get((sys.argv[1:] or ["header"])[0]) or sys.exit(__doc__)
ORDER_IDS = [f"SAGA-CHECK-{uuid.uuid4().hex[:12]}" for _ in range(STEPS[-1].order + 1)]


def read_key(name, prefix):
    key = (os.environ.get(name) or getpass.getpass(f"{name}: ")).strip()
    if not key.startswith(prefix):
        sys.exit(f"{name}은(는) {prefix}로 시작하는 테스트 키여야 합니다.")
    return key


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        url = urllib.parse.urlparse(self.path)
        if url.path == "/":
            content = page().encode()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(content)))
            self.end_headers()
            self.wfile.write(content)
            self.server.finished = len(results) == len(STEPS)
            return
        kind, _, index = url.path.strip("/").partition("/")
        # 주소에 단계 번호를 넣어, 새로고침이나 뒤로 가기로 같은 결과를 두 번 처리하지 않는다
        if kind in ("success", "fail") and index == str(len(results)) and len(results) < len(STEPS):
            query = {key: values[0] for key, values in urllib.parse.parse_qs(url.query).items()}
            finish(STEPS[len(results)], kind, query)
        self.send_response(302)
        self.send_header("Location", "/")
        self.end_headers()

    def log_message(self, *args):
        pass  # 쿼리의 paymentKey를 로그에 남기지 않는다


try:
    server = HTTPServer(("127.0.0.1", PORT), Handler)
    server.finished = False
except OSError:
    sys.exit(f"{PORT} 포트를 이미 쓰고 있습니다. 전에 실행한 확인 스크립트가 있으면 Ctrl+C로 끄고 다시 실행하세요.")
CLIENT_KEY = read_key("TOSS_CLIENT_KEY", "test_ck_")
SECRET_KEY = read_key("TOSS_SECRET_KEY", "test_sk_")
results = []


def call(method, path, body=None, headers=None):
    auth = base64.b64encode(f"{SECRET_KEY}:".encode()).decode()
    request = urllib.request.Request(API + path, method=method,
                                     data=json.dumps(body).encode() if body else None,
                                     headers={"Authorization": f"Basic {auth}", "Content-Type": "application/json",
                                              **(headers or {})})
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            return json.load(response).get("status")
    except urllib.error.HTTPError as error:
        payload = json.loads(error.read() or b"{}")
        return f"{error.code} {payload.get('code')}: {payload.get('message')}"


def record(step, window, confirm, payment_key=None):
    key_path = f"/v1/payments/{urllib.parse.quote(payment_key, safe='')}" if payment_key else None
    result = {"단계": step.title, "결제창": window, "승인": confirm,
              "paymentKey로 조회": call("GET", key_path) if key_path else "-",
              "주문 번호로 조회": call("GET", f"/v1/payments/orders/{ORDER_IDS[step.order]}")}
    results.append(result)
    print(json.dumps(result, ensure_ascii=False), flush=True)
    if step.retry:
        print(f"\n결론: 실패한 뒤 상태가 [{results[-2]['주문 번호로 조회']}]인 주문 번호로 "
              f"재결제 {'가능' if confirm == 'DONE' else '불가'}\n", flush=True)


def finish(step, kind, query):
    """결제창에서 돌아온 결과를 처리한다. 확인하려는 상황이 아니면 기록하지 않고 같은 단계를 다시 하게 한다."""
    if kind == "success" and step.auth == "FORCE_SUCCESS" and query.get("orderId") == ORDER_IDS[step.order]:
        headers = {"Idempotency-Key": query["paymentKey"]}
        if step.confirm == "테스트 헤더":
            headers["TossPayments-Test-Code"] = TEST_CODE
        confirm = call("POST", "/v1/payments/confirm", headers=headers, body={
            "paymentKey": query["paymentKey"], "orderId": ORDER_IDS[step.order],
            "amount": AMOUNT + (100 if step.confirm == "틀린 금액" else 0)})
        return record(step, "인증 성공", confirm, query["paymentKey"])
    code = query.get("code")
    broken = code in ("UNAUTHORIZED_KEY", "INVALID_CLIENT_KEY", "SDK_ERROR")
    closed = code in ("USER_CANCEL", "PAY_PROCESS_CANCELED") and step.auth != "FORCE_FAIL"
    if kind == "fail" and step.confirm == "정상" and not broken and not closed:
        return record(step, f"{code}: {query.get('message')}", "요청하지 않음")
    return print(f"이 단계를 다시 시도하세요. (결제창 결과: {kind} {code}: {query.get('message')})", flush=True)


def page():
    header = "".join(f"<th>{name}</th>" for name in (results[0] if results else ()))
    rows = "".join("<tr>" + "".join(f"<td>{html.escape(str(value))}</td>" for value in result.values()) + "</tr>"
                   for result in results)
    now = len(results)
    step = STEPS[min(now, len(STEPS) - 1)]
    button = f"<button id='pay'>{step.title}</button>" if now < len(STEPS) else \
        "<p>끝났습니다. 터미널의 결과를 기록하세요.</p>"
    return f"""<!doctype html><meta charset="utf-8"><title>토스 재결제 확인</title>
<style>body{{font-family:sans-serif;margin:40px}}td,th{{border:1px solid #ccc;padding:8px}}button{{padding:12px 20px}}</style>
<h1>토스 재결제 확인</h1><p>주문 번호: {ORDER_IDS[step.order]}</p>
<table><tr>{header}</tr>{rows}</table><br>{button}
<script src="https://js.tosspayments.com/v1/payment"></script>
<script>
const button = document.getElementById('pay');
if (button) button.onclick = async () => {{
  try {{
    await TossPayments({json.dumps(CLIENT_KEY)}).requestPayment('카드', {{
      amount: {AMOUNT}, orderId: {json.dumps(ORDER_IDS[step.order])}, orderName: 'Saga 재결제 확인',
      successUrl: location.origin + '/success/{now}', failUrl: location.origin + '/fail/{now}',
      _skipAuth: '{step.auth}',
    }});
  }} catch (e) {{
    location.href = '/fail/{now}?' + new URLSearchParams({{code: e.code || 'SDK_ERROR', message: e.message || ''}});
  }}
}};
</script>"""


print(f"http://localhost:{PORT} 를 여세요. 주문 번호: {', '.join(ORDER_IDS)}", flush=True)
while not server.finished:
    server.handle_request()
