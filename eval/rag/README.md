# RAG 평가 세트와 도구

자연어 검색(REQ-03)의 정확도 평가용 질의 목록과 스크립트. 설계: Docs `design/server/rag_design.md` 13절.
지표(hit@3 = SRS 4.6 "Top-3 포함 확률", MRR@10, 정답 없음 판정 정확도, 지연)는 `run_eval.py` 가 계산한다(아래 "평가 실행").

## 형식 (`queries.yaml`)

```yaml
version: 1
queries:
  - id: sit-001          # 범주 접두어 3글자 + 일련번호. 한 번 정하면 바꾸지 않는다(결과 비교 키)
    split: dev           # dev | test
    category: situation  # 아래 표
    query: 누가 넘어진 영상   # 사용자가 칠 문장 그대로, 1~200자(검색 API 제한)
    relevant: []         # 정답 episode_key 목록 (Loitering = episodeId, 그 외 = event_id)
    reference_time: 2026-12-08T21:30:00+09:00   # 이 질의의 "지금". 오프셋 필수. 정하기 전엔 null
    note: Fall 전체       # 선택. 왜 이 질의인지, 무엇을 시험하는지
```

| category | 접두어 | 시험하는 것 |
|---|---|---|
| `situation` | `sit` | 넘어짐 / 머묾 / 나감 — 텍스트 신호(렌더링 문장) |
| `appearance` | `app` | 옷 색 등 시각적 특징 — `frame` / `person` 이미지 신호 |
| `time` | `tim` | 규칙 기반 시간 파서(8.1) → 날짜·`hour_kst` 필터 |
| `person` | `per` | 이름 → 이벤트 ID(Postgres) 필터 |
| `compound` | `cmp` | 둘 이상 조건 결합, 완화 임계 τ' |
| `no_match` | `non` | 정답 없음 — 임계 보정용, **필수**. `relevant` 는 항상 `[]` |

## 규칙

- **정답 단위는 episode_key** — 결과를 체류(episode) 단위로 접으므로(5번 결정) 같은 체류의 STARTED/ENDED 는 정답 하나다.
  정답이 여럿이면 그중 하나라도 Top-3 에 들면 hit.
- **dev 로만 조정, 최종 수치는 test 로만.** 템플릿 문구·임계(τ, τ')·RRF 등은 dev 결과만 보고 바꾼다. test 결과를 본 뒤
  질의나 정답을 고치지 않는다(고쳤다면 보고서에 적는다).
- 규모: 50문 이상, 범주마다 dev/test 양쪽에 있도록.
- 라벨링: 13.3절 — 재생 시작 시각 T0 와 이벤트 `wall_time − T0` 를 대본 장면 시각과 대조, 대표 프레임으로 눈 확인.
- `relevant: []` 는 두 뜻이 겹친다: no_match 의 정답, 그리고 "아직 라벨 안 함". 검사 스크립트는 no_match 가 아닌데 비어 있으면
  라벨 누락으로 본다.

## 상대 시간 질의: `reference_time`

"어제", "지난주", "화요일" 같은 상대 날짜는 **언제 묻느냐**에 따라 정답이 바뀐다. 평가를 언제 돌려도 같은 결과가 나오도록
질의마다 `reference_time`(그 질의를 던진 "지금")을 기록하고, 평가 때 서버가 그 시각을 "지금"으로 써서 시간 표현을 푼다.

- **값 정하기**: 코퍼스 재생 일정(13.3절 4)을 기준으로 정한다. 예: 세트 B 를 2026-12-08(화) 19:00 에 재생했다면
  "어제 저녁" 질의의 `reference_time` 은 2026-12-09 의 아무 시각. 상대 날짜가 없는 질의도 값을 넣는다(평가 도구가 항상 같은 방식으로 호출하게).
- **서버 쪽**: `POST /api/search` 요청의 `referenceTime`(ISO 8601, 오프셋 필수)을 **평가 모드 서버**
  (`spatialcam.rag.eval-mode=true`, 환경 변수 `RAG_EVAL_MODE=true`)만 받아 "지금"으로 쓴다. 평가 모드가 아닌 서버(운영)는 이 값을
  받지 않는다(조용히 무시하지 않고 400) — 사용자가 시간을 조작해 다른 기간을 보는 경로가 운영에 생기지 않게(rag_design 2절 18번).
- `run_eval.py` 는 `reference_time` 을 그대로 실어 보내고, 응답 `interpreted`(from/to/hours/people/text)를 질의별 CSV 에 같이
  기록한다(파서 오류와 검색 오류를 분리해서 보려고).

## 검사

```bash
pip install pyyaml
python3 eval/rag/check_queries.py            # 형식 검사 + split×category 집계, 라벨 누락은 경고
python3 eval/rag/check_queries.py --strict   # 평가 직전: 라벨·reference_time 누락, 50문 미만, split 별 no_match 없음도 실패
```

## 라벨링용 이벤트 목록 (`export_events.py`)

```bash
python3 eval/rag/export_events.py --t0 2026-12-05T19:00:00+09:00     # T0 = 재생 시작 시각 → t_minus_t0_s 열
python3 eval/rag/export_events.py --since 2026-12-05T00:00:00+09:00 --all-types
```

- 평가 사용자의 이벤트(기본: 검색 대상 FALL·LOITERING·TRANSIT)를 시간순 CSV 로: `event_id`, **`episode_key`**(정답 단위),
  종류, KST 시각, T0 기준 경과 초, 설명, 대표 프레임(`keyframe_url`)·클립·사진 링크.
- 이벤트·링크는 API(`GET /api/events`)로, episode_key 는 Postgres(`docker exec <컨테이너> psql`, `--pg-*` 로 바꿈)에서 읽는다.
  psql 을 못 부르면 Loitering 의 episode_key 는 빈칸 — STARTED·ENDED 를 손으로 묶는다.
- 링크는 기한이 있는 presigned URL 이다(만료되면 다시 뽑는다). 설명에 등록 이름이 들어 있을 수 있어 결과는 `eval/rag/results/`(git 제외)에 둔다.

## 평가 실행 (`run_eval.py`)

서버를 **평가 모드**(`RAG_EVAL_MODE=true`)로 띄우고 평가 전용 사용자로 로그인한다. 자격 증명은 환경 변수
`EVAL_USERNAME`/`EVAL_PASSWORD`, `--credentials <파일>`(첫 줄 사용자 이름, 둘째 줄 비밀번호), 둘 다 없으면 입력받는다.
자격 증명 파일과 `--out` 은 레포 밖이나 `.local/`(git 제외) 아래에 둔다 — 결과 CSV 에는 이벤트 설명(등록 이름 포함)이 들어간다.

```bash
python3 eval/rag/check_queries.py --strict                        # 관문
python3 eval/rag/run_eval.py --split dev                          # 운영과 같은 검색 한 열(full)
python3 eval/rag/run_eval.py --split test --columns table         # 절제 표 전체
```

- **절제 표의 열**(rag_design 13.2): 요청의 평가 전용 `ablation` 필드로 고른다 — 재기동 없이 한 실행에서 모든 열.
  평가 모드가 아닌 서버는 `ablation` 도 400.

  | 열 | 신호 | 시간·사람 필터 | 완화 임계 τ′ |
  |---|---|---|---|
  | `text` | text | 끔 — 검색어 전체를 임베딩(해석기 없는 기준선) | 끔 |
  | `frame` | text + frame | 끔 | 끔 |
  | `person` | text + frame + person | 끔 | 끔 |
  | `filters` | 셋 다 | 켬 | 끔 |
  | `full` | 셋 다 | 켬 | 켬 — 운영과 같음(ablation 을 싣지 않음) |

- 결과: `eval/rag/results/<시각>/` 에 열마다 `<열>.csv`(질의별: 순위·hit@3·RR@10·지연·상위 episode_key·해석),
  `summary.md`(보고서용 표 + 범주별), `summary.json`.
- 지표: hit@3·MRR@10 은 정답이 있는 질의만, 서버가 noMatch 로 답하면 놓친 것. 정답 없음 정확도 = no_match 질의 중 noMatch 비율,
  잘못된 정답 없음 = 정답이 있는 질의 중 noMatch 비율. 지연은 클라이언트가 잰 순차 요청의 p50/p95(동시 부하는 k6).
  라벨 없는 질의는 지표에서 빼고 목록만 적는다.
- 서버 쪽 구간별 지연(파싱·임베딩·Qdrant·표시)은 서버 INFO 로그 `search: ... stages=names:…,parse:…,embed:…` 에 있다(원문 없음).

## 정답 없음 임계 보정 (`calibrate.py`)

```bash
python3 eval/rag/run_eval.py --split dev --out eval/rag/results/dev-cal   # 서버 임계는 기본(-1 = 모두 통과)인 채로
python3 eval/rag/calibrate.py eval/rag/results/dev-cal                     # → calibration.md(값·전후 지표), frontier.csv(곡선)
```

- 입력: 평가 모드 응답의 `debug.topCosines` — 임계 판정 **전** 1위 결과의 신호별 cosine(`run_eval` 이 CSV `top_cosines` 열에 남김).
  운영 서버 응답에는 `debug` 필드 자체가 없다. 필터만 질의는 null(임계 미적용), 의미 검색 후보가 없으면 `{}`.
- 서버와 같은 판정식(1위의 신호별 cosine 중 하나라도 임계 이상이면 표시, 시간·사람 조건이 있으면 τ′)으로 임계 조합을 오프라인 대입해,
  hit@3 손실 ≤ 3%p(`--max-loss`) 안에서 정답 없음 정확도가 가장 높은 τ·τ′ 를 고른다(손실 예산은 τ·τ′ 가 나눠 쓴다).
- 입력은 `full` 열만 — 운영 임계를 정하므로 운영과 같은 검색이어야 한다(절제 열은 판정 조건이 다르다: `filters` 는 항상 τ,
  `text`·`frame`·`person` 은 조건 없음).
- 후보 임계는 이웃한 관측 cosine 사이 구간의 **중점**(넷째 자리) — 같은 판정을 내는 구간에서 가운데를 골라, dev 에서 겨우 통과한
  정답이 test 에서 살짝 낮게 나와도 덜 떨어지게. 최댓값과 1 사이 중점("그 신호로는 통과 없음")과 −1(끔)도 후보.
- 거부하는 입력(보정이 조용히 틀어지지 않게): dev 가 아님 · 실패한 질의가 있음 · 서버 임계가 켜진 채 돌림(1위가 있는데 noMatch —
  판정 전 순위를 모름) · **CLIP degrade**(`debug.signals` 가 text·frame·person 전부가 아님 — 이미지 신호 없이 잰 cosine 이
  섞이면 frame·person 임계가 틀어진다). `run_eval` 은 400(평가 모드 아님)·401(로그인 만료·서버 재시작)이면 바로 멈춘다.
- 나온 값은 `application.properties` 의 `spatialcam.rag.threshold.*` 기본값으로(6-4 S6), 그 뒤 test 로 보고.
