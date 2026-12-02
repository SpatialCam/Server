// 6-4 S4 — 동시 검색 부하 (T4 "동시 30 p95", 계획 §7 포화 지점). README.md 에 실행법·기록 형식.
//
//   EVAL_USERNAME=… EVAL_PASSWORD=… k6 run eval/load/search_30vu.js                 # 30 VU × 5분(기본)
//   MODE=ramp … k6 run eval/load/search_30vu.js                                    # 10→50 VU 단계(포화 지점)
//
// 자격 증명은 환경 변수로만(명령 인자 -e 로 주지 않는다 — 프로세스 목록·셸 기록에 남는다). 비밀번호·토큰은 출력하지 않는다.
// 로그인은 setup() 에서 한 번 — 토큰(Bearer)을 모든 VU 가 같이 쓴다. 로그인 시도 제한·nginx auth 존에 걸리지 않게.
// 용량(지연) 측정은 앱 포트로 직접(BASE_URL=http://127.0.0.1:8080, EC2 에서는 호스트에서 실행) — nginx api_req(30 r/s)를 거치면
// 앱보다 nginx 한도를 재게 된다. nginx 를 거친 429 동작은 S5 에서 따로 본다.
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

const BASE_URL = (__ENV.BASE_URL || 'http://127.0.0.1:8080').replace(/\/$/, '');
const MODE = __ENV.MODE || 'steady';
const VUS = parseInt(__ENV.VUS || '30', 10);
const DURATION = __ENV.DURATION || '5m';
// VU 하나가 응답을 받은 뒤 다음 검색까지 쉬는 시간(초). 기본 0 = 닫힌 루프: 늘 30개가 동시에 처리 중 — "동시 30명" 의 가장 나쁜 경우
const THINK_S = parseFloat(__ENV.THINK_S || '0');
// 평가 모드 서버에서만(운영에서 보내면 400). 비우면 보내지 않는다
const REFERENCE_TIME = __ENV.REFERENCE_TIME || '';
const P95_MS = parseInt(__ENV.P95_MS || '2000', 10);   // 설계 14절: 서버 p95 ≤ 2 s (SRS 3 s 중 화면 몫 제외)

// 의미 질의(임베딩 + Qdrant) 위주, 필터만으로 풀리는 질의(시간·사람) 약 20 %. 평가 세트와 같은 말투, 정답은 보지 않는다
const SEMANTIC = [
  '누가 넘어진 영상', '사람이 한참 앉아 있던 장면', '화면 밖으로 나간 사람', '거실에서 넘어진 사람',
  '빨간 옷 입은 사람', '검은색 상의 입은 사람이 지나간 장면', '흰 옷 입은 사람이 앉아 있던 장면',
  '빨간 옷 입은 사람이 화면 밖으로 나간 장면', '어제 엄마가 넘어진 영상', '파란 옷 입은 사람이 지나간 장면',
  '두 사람이 함께 있던 장면', '소파에 오래 앉아 있던 사람',
];
const FILTER_ONLY = ['어제 영상', '오늘 영상', '어제 저녁 영상', '새벽에 움직인 사람', '엄마 나온 영상'];

const scenarios = {
  steady: { executor: 'constant-vus', vus: VUS, duration: DURATION },
  ramp: {
    executor: 'ramping-vus', startVUs: 10, gracefulRampDown: '10s',
    stages: [10, 20, 30, 40, 50].flatMap((v) => [{ target: v, duration: '20s' }, { target: v, duration: '1m' }]),
  },
};
if (!scenarios[MODE]) {
  throw new Error(`MODE must be steady or ramp (got ${MODE})`);
}

export const options = {
  scenarios: { search: scenarios[MODE] },
  thresholds: {
    'http_req_duration{name:search}': [`p(95)<${P95_MS}`],
    'http_req_failed{name:search}': ['rate<0.01'],
    'http_reqs{name:search}': ['count>0'],   // 검색이 한 번도 안 나간 실행(로그인 실패 등)은 실패로. 요약의 검색 건수도 여기서
    checks: ['rate>0.99'],
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

const searchMs = { semantic: new Trend('search_semantic_ms', true), filter: new Trend('search_filter_ms', true) };
const tooMany = new Counter('search_429');
// 서버 bulkhead 거절(503 + Retry-After) — 장애 503(Retry-After 없음)과 따로 센다
const busy = new Counter('search_busy');

export function setup() {
  const user = __ENV.EVAL_USERNAME;
  const password = __ENV.EVAL_PASSWORD;
  if (!user || !password) {
    throw new Error('set EVAL_USERNAME and EVAL_PASSWORD in the environment');
  }
  const res = http.post(`${BASE_URL}/api/auth/login`, JSON.stringify({ username: user, password }),
    { headers: { 'Content-Type': 'application/json' }, tags: { name: 'login' } });
  if (res.status !== 200) {
    throw new Error(`login failed: HTTP ${res.status}`);   // 본문은 찍지 않는다
  }
  return { token: res.json('access_token') };
}

export default function (data) {
  const filter = Math.random() < 0.2;
  const pool = filter ? FILTER_ONLY : SEMANTIC;
  const body = { query: pool[Math.floor(Math.random() * pool.length)] };
  if (REFERENCE_TIME) {
    body.referenceTime = REFERENCE_TIME;
  }
  const kind = filter ? 'filter' : 'semantic';
  const res = http.post(`${BASE_URL}/api/search`, JSON.stringify(body), {
    headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${data.token}` },
    tags: { name: 'search', kind },
    timeout: '30s',
  });
  if (res.status === 429) {
    tooMany.add(1);
  }
  // Retry-After 가 있으면 그만큼 쉬고 다시 — 사용자가 잠시 뒤 다시 누르는 간격의 모형(대시보드는 이 헤더를 읽지 않는다).
  // 닫힌 루프에서 거절된 VU 가 쉬지 않고 두드리지 않게 하는 목적도 있다
  const retryAfter = Number(res.headers['Retry-After']);
  if (res.status === 503 && retryAfter > 0) {
    busy.add(1);
    sleep(retryAfter);
  }
  check(res, {
    'search 200': (r) => r.status === 200,
    'search answered (items or noMatch)': (r) => r.status === 200
      && (Array.isArray(r.json('items')) || r.json('noMatch') === true),
  });
  if (res.status === 200) {
    searchMs[kind].add(res.timings.duration);
  }
  if (THINK_S > 0) {
    sleep(THINK_S * (0.5 + Math.random()));   // ±50 % 흔들어 VU 들이 같은 박자로 몰리지 않게
  }
}

// 표 T4 에 옮길 값만 짧게 + 전체 JSON(SUMMARY_JSON 경로가 있으면). k6 원격 jslib 없이 동작하게 직접 적는다
export function handleSummary(data) {
  const m = data.metrics;
  const t = (name) => (m[name] ? m[name].values : null);
  const ms = (v) => (v === undefined ? '-' : `${Math.round(v)}`);
  const row = (label, v) => (v ? `${label.padEnd(10)}${v.count !== undefined ? ` n=${v.count}` : ''}  p50=${ms(v.med)}  p95=${ms(v['p(95)'])}  p99=${ms(v['p(99)'])}  max=${ms(v.max)} ms` : `${label}: (none)`);
  const all = t('http_req_duration{name:search}') || t('http_req_duration');
  const reqs = t('http_reqs{name:search}');
  const failed = t('http_req_failed{name:search}') || t('http_req_failed');
  const lines = [
    `mode=${MODE} vus=${MODE === 'steady' ? VUS : '10..50'} duration=${MODE === 'steady' ? DURATION : 'stages'} think=${THINK_S}s base=${BASE_URL}`,
    row('search', all ? { ...all, count: reqs ? reqs.count : undefined } : null),
    row('semantic', t('search_semantic_ms')),
    row('filter', t('search_filter_ms')),
    `rps=${reqs ? reqs.rate.toFixed(1) : '-'}  failed=${failed ? (failed.rate * 100).toFixed(2) : '-'}%  429=${t('search_429') ? t('search_429').count : 0}  busy503=${t('search_busy') ? t('search_busy').count : 0}`,
    `thresholds: ${Object.entries(m).filter(([, v]) => v.thresholds).map(([k, v]) => `${k} ${Object.values(v.thresholds).every((x) => x.ok) ? 'ok' : 'FAILED'}`).join('; ')}`,
    '',
  ];
  const out = { stdout: lines.join('\n') };
  if (__ENV.SUMMARY_JSON) {
    out[__ENV.SUMMARY_JSON] = JSON.stringify(data, null, 2);
  }
  return out;
}
