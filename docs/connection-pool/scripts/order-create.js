import http from 'k6/http';
import exec from 'k6/execution';
import { Counter, Trend } from 'k6/metrics';

// 매 요청마다 다른 회원으로 주문을 만든다. OFFSET부터 순서대로 회원 ID를 쓴다.
const OFFSET = Number(__ENV.OFFSET);
const ok = new Counter('ok'), unavailable = new Counter('s503'), other = new Counter('other');
const okMs = new Trend('ok_ms', true);

export const options = {
  scenarios: { order: { executor: 'constant-vus', vus: Number(__ENV.VUS), duration: __ENV.DURATION, gracefulStop: '70s' } },
  summaryTrendStats: ['avg', 'med', 'p(95)', 'max'],
};

export default function () {
  const id = OFFSET + exec.scenario.iterationInTest + 1;
  const res = http.post('http://127.0.0.1:18083/api/v1/orders',
    JSON.stringify({ cartItemIds: [id], zipCode: '06234', baseAddress: '서울시 강남구', detailAddress: '101호' }),
    { timeout: '70s', headers: { 'Content-Type': 'application/json', 'X-Gateway-Auth': 'bench', 'X-Member-Id': String(id),
        'X-Member-Role': 'USER', 'X-Member-State': 'ACTIVE', 'X-Idempotency-Key': `bench-${id}` } });
  if (res.status === 201) { ok.add(1); okMs.add(res.timings.duration); }
  else if (res.status === 503) unavailable.add(1);
  else { other.add(1); if (exec.scenario.iterationInTest < 3) console.error(res.status, res.body); }
}

export function handleSummary(d) {
  const v = (m, k) => d.metrics[m] ? d.metrics[m].values[k] : 0;
  return { [__ENV.OUT]: JSON.stringify({ ok: v('ok', 'count'), s503: v('s503', 'count'), other: v('other', 'count'),
    allMedMs: v('http_req_duration', 'med'), okMedMs: v('ok_ms', 'med'), okP95Ms: v('ok_ms', 'p(95)'), okMaxMs: v('ok_ms', 'max'),
    seconds: d.state.testRunDurationMs / 1000 }) };
}
