# bench — 후보 모델 CPU 지연

rag_design 10절 후보(텍스트 3종, CLIP 2종)의 CPU 지연을 잰다. 모델 선택(6-0)과 EC2 인스턴스 크기 결정(14절 "질의 임베딩 p95 < 1 s @ 동시 30")의 입력.

```bash
cd embedding && . .venv/bin/activate
python -m bench.bench                       # 후보 전부, torch 기본 스레드
python -m bench.bench --threads 2,4         # vCPU 2 / 4 를 흉내 (스레드 수마다 다시 측정)
python -m bench.bench --text BAAI/bge-m3 --clip none --repeat 50
```

- 서비스와 같은 코드 경로(`app.models` 백엔드 + `app.service` 정규화)를 잰다. HTTP·JSON 직렬화는 포함하지 않는다.
- 모델마다 새 프로세스(spawn) — 앞 모델의 메모리·캐시가 섞이지 않고, "최대 RSS"가 그 모델만의 값이 된다.
- 열 의미

| 열 | 뜻 | 쓰이는 곳 |
|---|---|---|
| 질의 1건 p50 / p95 | 질의 1문장(텍스트 질의 / CLIP 텍스트) 또는 대표 프레임 1장 | 검색 지연 예산(14절), 클립 1개 인덱싱 |
| 배치 32 p50 / 건당 | passage 32문장 또는 640×360 프레임 32장 | 인덱싱 워커 배치(9.3절), 재구축 시간 |
| 최대 RSS | 로드 + 측정 중 프로세스 최고 메모리 | 인스턴스 메모리 |

- **한계**: 동시성은 재지 않는다(1건씩 순차). 동시 30명은 6-4 에서 서비스에 k6 로. `--threads` 는 torch 스레드만 제한하므로
  실제 vCPU 수가 적은 기계와 같지 않다 — EC2 수치는 EC2 에서 다시 잰다.
- 결과를 문서에 옮길 때는 출처 태그(`[실측-노트북 WSL2]` 등)와 CPU·스레드 수를 같이 적는다.
