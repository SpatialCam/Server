# RAG 평가 세트

자연어 검색(REQ-03)의 정확도 평가용 질의 목록. 설계: Docs `design/server/rag_design.md` 13절.
지표(hit@3 = SRS 4.6 "Top-3 포함 확률", MRR@10, 정답 없음 판정 정확도)는 평가 도구(`tools/rag-eval/`, 6-4)가 계산한다.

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
- **서버 쪽 (6-1 에서 구현, 지금은 형식만)**: 검색 요청에 기준 시각을 실어 보내면, **비운영 프로필에서만 켜지는 설정**
  (`spatialcam.search.debug-reference-time=true`, 절제용 `spatialcam.search.debug-signals` 와 같은 방식)이 켜져 있을 때만
  QueryParser 가 그 시각을 "지금"으로 쓴다. 설정이 꺼진 서버(운영)는 이 값을 받지 않는다(조용히 무시하지 않고 400) —
  사용자가 시간을 조작해 다른 기간을 보는 경로가 운영에 생기지 않게. 요청 필드 이름·응답 `interpreted` 표시는 6-1 에서 확정.
- 평가 도구(`tools/rag-eval/`)는 `reference_time` 을 그대로 실어 보내고, 응답 `interpreted` 의 from/to 가 기대 범위인지도 같이 기록한다
  (파서 오류와 검색 오류를 분리해서 보려고).

## 검사

```bash
pip install pyyaml
python3 eval/rag/check_queries.py            # 형식 검사 + split×category 집계, 라벨 누락은 경고
python3 eval/rag/check_queries.py --strict   # 평가 직전: 라벨·reference_time 누락, 50문 미만, split 별 no_match 없음도 실패
```
