"""토스 테스트 환경 확인: 승인이 거절된 뒤 같은 주문 번호로 다시 결제할 수 있는가.

실행
  python3 docs/order-saga/scripts/toss_retry_check.py
  브라우저에서 http://localhost:18095 를 열고 버튼을 차례로 세 번 누른다.

키는 TOSS_CLIENT_KEY, TOSS_SECRET_KEY 환경 변수에서 읽고, 없으면 물어본다. 화면과 로그에는 남기지 않는다.
테스트 키(test_)가 아니면 실행하지 않는다.

순서 (세 번 모두 같은 주문 번호를 쓴다)
  1. 결제창 인증 후 승인을 요청한다. TossPayments-Test-Code 헤더로 거절을 만든다
  2. 다시 인증하고 승인한다. 확인하려는 것은 이 결과다
  3. 이미 승인된 주문 번호로 한 번 더 시도한다. 거절되어야 정상이다 (대조군)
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
from http.server import BaseHTTPRequestHandler, HTTPServer

PORT = 18095
AMOUNT = 1000
TEST_CODE = "INVALID_CARD_EXPIRATION"
API = os.environ.get("TOSS_API_BASE", "https://api.tosspayments.com")
ORDER_ID = f"SAGA-CHECK-{uuid.uuid4().hex[:12]}"
STEPS = ["1. 승인 거절 만들기", "2. 같은 주문 번호로 다시 결제", "3. 승인된 주문 번호로 한 번 더 (대조군)"]


def read_key(name, prefixes):
    key = os.environ.get(name) or getpass.getpass(f"{name}: ")
    if not key.startswith(prefixes):
        sys.exit(f"{name}은(는) {' 또는 '.join(prefixes)}로 시작하는 테스트 키여야 합니다.")
    return key.strip()


CLIENT_KEY = read_key("TOSS_CLIENT_KEY", ("test_ck_",))
SECRET_KEY = read_key("TOSS_SECRET_KEY", ("test_sk_",))
results = []
handled = set()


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


def record(window, confirm):
    result = {"step": STEPS[len(results)], "결제창": window, "승인": confirm,
              "주문 번호로 조회": call("GET", f"/v1/payments/orders/{ORDER_ID}")}
    results.append(result)
    print(json.dumps(result, ensure_ascii=False), flush=True)
    if len(results) == 2:
        print(f"\n결론: 거절된 뒤 같은 주문 번호로 재결제 {'가능' if confirm == 'DONE' else '불가'}\n", flush=True)


def page():
    rows = "".join("<tr>" + "".join(f"<td>{html.escape(str(value))}</td>" for value in result.values()) + "</tr>"
                   for result in results)
    done = len(results) == len(STEPS)
    button = "<p>끝났습니다. 터미널의 결과를 기록하세요.</p>" if done else \
        f"<button id='pay'>{STEPS[len(results)]}</button>"
    return f"""<!doctype html><meta charset="utf-8"><title>토스 재결제 확인</title>
<style>body{{font-family:sans-serif;margin:40px}}td,th{{border:1px solid #ccc;padding:8px}}button{{padding:12px 20px}}</style>
<h1>토스 재결제 확인</h1><p>주문 번호: {ORDER_ID}</p>
<table><tr><th>단계</th><th>결제창</th><th>승인</th><th>주문 번호로 조회</th></tr>{rows}</table><br>{button}
<script src="https://js.tosspayments.com/v1/payment"></script>
<script>
const button = document.getElementById('pay');
if (button) button.onclick = async () => {{
  try {{
    await TossPayments({json.dumps(CLIENT_KEY)}).requestPayment('카드', {{
      amount: {AMOUNT}, orderId: {json.dumps(ORDER_ID)}, orderName: 'Saga 재결제 확인',
      successUrl: location.origin + '/success', failUrl: location.origin + '/fail',
      _skipAuth: 'FORCE_SUCCESS',
    }});
  }} catch (e) {{
    location.href = '/fail?' + new URLSearchParams({{code: e.code || 'SDK_ERROR', message: e.message || ''}});
  }}
}};
</script>"""


class Handler(BaseHTTPRequestHandler):
    def do_GET(self):
        url = urllib.parse.urlparse(self.path)
        query = {key: values[0] for key, values in urllib.parse.parse_qs(url.query).items()}
        if url.path == "/":
            content = page().encode()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(content)))
            self.end_headers()
            self.wfile.write(content)
            return
        if len(results) < len(STEPS):
            if url.path == "/success" and query.get("orderId") == ORDER_ID and query["paymentKey"] not in handled:
                handled.add(query["paymentKey"])  # 새로고침으로 두 번 승인하지 않는다
                headers = {"Idempotency-Key": query["paymentKey"]}
                if not results:
                    headers["TossPayments-Test-Code"] = TEST_CODE
                record("인증 성공", call("POST", "/v1/payments/confirm", headers=headers, body={
                    "paymentKey": query["paymentKey"], "orderId": ORDER_ID, "amount": AMOUNT}))
            elif url.path == "/fail":
                reason = f"{query.get('code')}: {query.get('message')}"
                if not results or query.get("code") in ("USER_CANCEL", "PAY_PROCESS_CANCELED"):
                    # 거절을 만들기 전이거나 직접 창을 닫은 경우는 확인할 상황이 아니므로 같은 단계를 다시 한다
                    print(f"결제창이 끝까지 진행되지 않았습니다. 다시 시도하세요. ({reason})", flush=True)
                else:
                    record(reason, "요청하지 않음")
        self.send_response(302)
        self.send_header("Location", "/")
        self.end_headers()

    def log_message(self, *args):
        pass  # 쿼리의 paymentKey를 로그에 남기지 않는다


print(f"http://localhost:{PORT} 를 여세요. 주문 번호: {ORDER_ID}", flush=True)
HTTPServer(("127.0.0.1", PORT), Handler).serve_forever()
