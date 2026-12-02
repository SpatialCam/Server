# eval/load — 동시 검색 부하 (6-4 S4, 보고서 표 T4·T5)

`search_30vu.js` 하나. 로그인은 `setup()` 에서 한 번, 그 Bearer 토큰을 모든 VU 가 같이 쓴다(로그인 시도 제한·nginx auth 존에 안 걸리게).
질의는 의미 질의(임베딩 + Qdrant) 약 80 %, 필터만으로 풀리는 질의(시간·사람) 약 20 % — 평가 세트와 같은 말투, 정답은 보지 않는다.

## 실행

k6 는 설치본 또는 공식 이미지(`grafana/k6`, v2.4.0 에서 확인). 자격 증명은 **환경 변수로만**(`-e` 인자는 프로세스 목록·셸 기록에 남는다):

```bash
read -r EVAL_USERNAME; read -rs EVAL_PASSWORD; export EVAL_USERNAME EVAL_PASSWORD   # 평가 사용자(카메라가 붙은 계정)
mkdir -p eval/load/results

# 동시 30 × 5분 (T4 "동시 30 p95")
SUMMARY_JSON=eval/load/results/$(date +%Y%m%d-%H%M)-steady30.json k6 run eval/load/search_30vu.js

# 포화 지점: 10→50 VU, 단계마다 20 s 올리고 1분 유지 (계획 §7 "p95 가 2 s 를 넘는 VU 수")
MODE=ramp SUMMARY_JSON=eval/load/results/$(date +%Y%m%d-%H%M)-ramp.json k6 run eval/load/search_30vu.js
```

Docker 로 돌릴 때(설치 없이): `docker run --rm -e EVAL_USERNAME -e EVAL_PASSWORD -e BASE_URL=http://host.docker.internal:8080 -v $PWD/eval/load:/scripts grafana/k6 run /scripts/search_30vu.js`
(`-e NAME` 처럼 값 없이 주면 셸 환경의 값을 넘긴다. WSL + Docker Desktop 에서는 `host.docker.internal` 이 WSL 의 127.0.0.1 에 닿는다.)

| 환경 변수 | 기본 | 뜻 |
|---|---|---|
| `BASE_URL` | `http://127.0.0.1:8080` | **앱 포트에 직접**. nginx 를 거치면 `api_req`·`search_req` 한도를 재게 된다(nginx 429 는 S5 시험에서 따로) |
| `MODE` | `steady` | `steady`(VUS × DURATION) / `ramp`(10→50) |
| `VUS` / `DURATION` | `30` / `5m` | steady 만 |
| `THINK_S` | `0` | 응답 뒤 다음 검색까지 쉼(±50 %). 0 = 닫힌 루프 — 늘 VUS 개가 처리 중인 "동시 30" 의 가장 나쁜 경우. 사람 흉내는 `THINK_S=3` |
| `REFERENCE_TIME` | (없음) | 평가 모드 서버에서만(운영 서버에 보내면 400 → 실패율로 드러난다) |
| `P95_MS` | `2000` | 통과 기준(설계 14절: 서버 p95 ≤ 2 s, SRS 3 s 중 화면 몫 제외) |
| `SUMMARY_JSON` | (없음) | k6 전체 요약 JSON 저장 경로 |

통과 기준(threshold): 검색 p95 < `P95_MS`, 검색 실패율 < 1 %, 응답 검사 > 99 %, 검색이 1건 이상. 하나라도 넘으면 종료 코드 99.

서버의 질의 임베딩 상한(`spatialcam.rag.query.concurrency`, 기본 8)이 차면 503 + `Retry-After: 1` 이 온다. 스크립트는 이것을
`busy503` 으로 따로 세고 Retry-After 만큼 쉰 뒤 다시 보낸다 — 사용자가 잠시 뒤 다시 누르는 간격의 모형이다(대시보드는 이 헤더를
읽지 않고 "잠시 후 다시" 만 띄운다). 실패율에는 들어간다. 과부하 보호를 볼 때는 실패율보다 **성공 처리량**(초당 200 수)이 포화 뒤에도
유지되는지를 본다. 거절된 검색은 서버의 검색 INFO 로그(stages)에 남지 않는다 — 서버 쪽에는 `search busy` WARN 요약(1분에 한 줄)만 있고,
보고서의 거절 수는 k6 의 `busy503` 을 쓴다.

## 어디서 재는가

- **노트북**: 서버 `bootRun` + `docker compose --profile rag up -d`(임베딩·Qdrant). 값은 `[실측-노트북]` — 상대 비교용.
- **EC2**(m7i-flex.large): 서버 호스트에서 `BASE_URL=http://127.0.0.1:8080`(published 포트, 앱 직접). flex 는 고정 성능이 아니다
  (AWS 설명: 기준 40 %, 대부분의 시간 100 %까지 [측정 아님]) — 같은 조건으로 **3회 돌려 중앙값**, 회차별 값도 같이 적는다.
  SSH 가 없으므로 SSM 세션에서 k6 이미지로 돌린다 — 스크립트는 배포 묶음에 들어 있고 받는 법·자격 증명은 deploy/RUNBOOK.md 12절:
  `docker run --rm --network host --env-file ~/load/eval.env -v ~/load:/scripts:ro grafana/k6 run /scripts/search_30vu.js`
  (호스트 네트워크라 127.0.0.1:8080 이 닿고, Docker Desktop 중계가 없다). 바깥 회선에서 재지 않는다(관리 접속은 SSM 셸만).
  값은 `[실측-EC2 m7i-flex.large]`.
- 부하 중 `docker stats` 를 같이 기록한다(임베딩 CPU·RSS, JVM RSS — 계획 §7 "vCPU 수 결정").

## 기록 형식 (보고서 T4)

stdout 의 요약 6줄을 그대로 옮기고, 환경을 같이 적는다:

```
[실측-노트북 i7-1165G7 / MX450, 2026-12-10] 코퍼스 N건, eval-mode off, THINK_S=0
mode=steady vus=30 duration=5m think=0s base=http://127.0.0.1:8080
search     n=…  p50=…  p95=…  p99=…  max=… ms
semantic    p50=…  p95=…  …
filter      p50=…  p95=…  …
rps=…  failed=…%  429=…
thresholds: …
docker stats: embedding …% CPU / … MiB, server … MiB, qdrant … MiB
```

순차 기준선(평시 p50/p95 435/482 ms, 백필 중 571/778 ms [실측-노트북 CPU])과 같은 표에 둔다. 구간별(파싱·임베딩·Qdrant·표시)은
서버 로그의 단계별 지연(6-4 S2)에서.
