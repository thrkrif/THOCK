"""주문 생성 커넥션 풀 측정. 사용법: python3 bench.py <단계 이름> <jar> <결과 폴더> [스프링 옵션...]
일회용 MySQL(127.0.0.1:13307, DB 이름 bench)과 Stub.java(127.0.0.1:18090)가 떠 있어야 한다."""
import json, os, re, subprocess, sys, threading, time, urllib.request as U
name, jar, out, opts = sys.argv[1], sys.argv[2], sys.argv[3], sys.argv[4:]
here = os.path.dirname(os.path.abspath(__file__)); os.makedirs(out, exist_ok=True)
java = os.environ.get('JAVA17', 'java')
get = lambda u: U.urlopen(U.Request(u, headers={'X-Gateway-Auth': 'bench'}), timeout=5).read().decode()
env = dict(os.environ, SECURITY_GATEWAY_INTERNAL_SECRET='bench', SECURITY_SERVICE_INTERNAL_SECRET='bench',
           JWT_SECRET_KEY='bench-only-secret-key-which-is-long-enough')
log = open(f'{out}/{name}.log', 'w')
app = subprocess.Popen([java, '-Xmx1g', '-jar', jar, '--spring.profiles.active=local', '--server.port=18083',
    '--spring.datasource.url=jdbc:mysql://127.0.0.1:13307/bench?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=Asia/Seoul&characterEncoding=UTF-8',
    '--spring.datasource.username=root', '--spring.datasource.password=', '--spring.jpa.hibernate.ddl-auto=create', '--spring.flyway.enabled=false',
    '--spring.kafka.bootstrap-servers=127.0.0.1:1', '--spring.kafka.listener.auto-startup=false',
    '--outbox.poller.enabled=false', '--market.metrics.enabled=false',
    '--custom.global.productServiceUrl=http://127.0.0.1:18090', '--custom.global.paymentServiceUrl=http://127.0.0.1:18090',
    '--logging.level.root=WARN', '--logging.level.org.hibernate.SQL=WARN', '--logging.level.com.thock=WARN', '--logging.level.feign=WARN',
    '--logging.level.org.springframework.cloud.openfeign=WARN', *opts], cwd=out, env=env, stdout=log, stderr=log)
def pool():
    t = get('http://127.0.0.1:18083/actuator/prometheus')
    f = lambda k: sum(float(x) for x in re.findall(rf'^hikaricp_{k}\{{[^}}]*\}} (\S+)', t, re.M))
    return {k: f(k) for k in ('connections_active', 'connections_pending', 'connections_max', 'connections_timeout_total',
                              'connections_usage_seconds_sum', 'connections_usage_seconds_count')}
offset = 0
def load(label, delay, vus, dur):
    global offset
    get(f'http://127.0.0.1:18090/delay/{delay}')
    before, samples, stop = pool(), [], threading.Event()
    def sample():
        while not stop.wait(0.5):
            try: samples.append(pool())
            except Exception as e: print('sample failed', e)
    th = threading.Thread(target=sample); th.start(); f = f'{out}/{name}-{label}.json'
    p = subprocess.run(['k6', 'run', '-q', '-e', f'OFFSET={offset}', '-e', f'VUS={vus}', '-e', f'DURATION={dur}s', '-e', f'OUT={f}',
                    f'{here}/order-create.js'], capture_output=True, text=True)
    if p.returncode or p.stderr: print(p.stderr[-800:])
    stop.set(); th.join(); after = pool(); r = json.load(open(f))
    offset += r['ok'] + r['s503'] + r['other'] + vus
    d = {k: after[k] - before[k] for k in before}
    r.update(stage=name, label=label, delayMs=delay, vus=vus, poolMax=after['connections_max'], okRps=r['ok'] / r['seconds'],
             maxActive=max(s['connections_active'] for s in samples), maxPending=max(s['connections_pending'] for s in samples),
             poolTimeouts=d['connections_timeout_total'],
             usageAvgMs=1000 * d['connections_usage_seconds_sum'] / max(1, d['connections_usage_seconds_count']))
    json.dump(r, open(f, 'w'), indent=1)
    print({k: round(v, 1) if isinstance(v, float) else v for k, v in r.items()}, flush=True)
try:
    for _ in range(90):
        try: get('http://127.0.0.1:18083/actuator/health'); break
        except Exception:
            assert app.poll() is None, 'app exited'; time.sleep(1)
    subprocess.run(['docker', 'exec', '-i', 'thock-pool-bench-mysql', 'mysql', '-uroot', 'bench'], stdin=open(f'{here}/seed.sql'), check=True, stdout=subprocess.DEVNULL)
    load('warmup', 10, 50, 10)
    for i in range(1, 4): load(f'normal{i}', 100, 100, 12)
    if os.environ.get('BENCH') != 'quick': load('slow', 1000, 200, 45)
finally:
    app.terminate(); app.wait(30)
