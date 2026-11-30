# embedding — RAG 임베딩 서비스 (Python)

서버가 검색 인덱싱·질의에 쓰는 벡터를 만든다. 설계: Docs `design/server/rag_design.md` 10절.
서버(Java)는 모델을 모르고 아래 API 만 안다. 모델별 규칙(e5 접두어, pooling, CLIP 전처리, 텍스트·이미지 인코더 짝)은 `app/models.py` 안에 숨긴다.

## API

| 엔드포인트 | 입력 | 출력 |
|---|---|---|
| `GET /health` | — | `{ready, text:{model, dim}, clip:{model, dim}}` — 로드 중 `200 ready=false`, 로드 실패 `503 + error` |
| `POST /v1/embed/text` | `{texts: [...], kind: "query" \| "passage"}` | `{model, dim, vectors}` |
| `POST /v1/embed/clip-text` | `{texts: [...]}` | `{model, dim, vectors}` |
| `POST /v1/embed/image` | multipart `image`(JPEG) + 선택 `boxes`(JSON 문자열 `[[x,y,w,h], ...]`, 이미지 px) | `{model, dim, frame, crops}` — `crops` 는 `boxes` 순서 |

- 모든 벡터는 L2 정규화(`app/service.py` 한 곳에서).
- 오류: 422 잘못된 요청(빈 목록·빈 문자열·`EMBED_MAX_BATCH` 초과·디코딩 불가 이미지·**경계 밖 박스**), 413 이미지 크기 초과, 503 모델 로드 중/실패.
  박스를 이미지 경계로 자르는 건 서버 몫(6절)이라 여기서는 조용히 자르지 않고 거부한다 — 좌표 변환 버그가 숨지 않게.
- 텍스트·문장은 로그에 남기지 않는다(12절).

## 모델 (환경 변수로 교체)

| 변수 | 기본값 | 후보 |
|---|---|---|
| `EMBED_TEXT_MODEL` | `intfloat/multilingual-e5-small` | `intfloat/multilingual-e5-base`, `BAAI/bge-m3` |
| `EMBED_CLIP_MODEL` | `Bingsu/clip-vit-base-patch32-ko` | `sentence-transformers/clip-ViT-B-32-multilingual-v1` (이미지는 `clip-ViT-B-32`) |
| `EMBED_THREADS` | torch 기본(코어 수) | |
| `EMBED_MAX_BATCH` | 64 | 요청당 texts / boxes 상한 |
| `EMBED_MAX_IMAGE_BYTES` | 5 MiB | |

기본값은 후보 중 가장 가벼운 조합이다. **최종 모델은 dev 세트 hit@3 + EC2 CPU 지연으로 고른다(6-0/6-4).**
후보 밖의 id 는 기동 시 거부한다(규칙을 모르는 모델을 조용히 잘못 쓰지 않게). 후보 추가 = `app/models.py` 레지스트리에 한 줄.

| 모델 | 숨긴 규칙 |
|---|---|
| multilingual-e5-* | `query: ` / `passage: ` 접두어 필수, mean pooling, max_seq_length 512 |
| bge-m3 (dense) | 접두어 없음, CLS pooling, max_seq_length 8192 → 512 로 제한 |
| clip-vit-base-patch32-ko | transformers `CLIPModel` 하나에 텍스트·이미지 인코더 |
| clip-ViT-B-32-multilingual-v1 | 텍스트 전용(증류) → 이미지는 `sentence-transformers/clip-ViT-B-32` 로 인코딩해야 같은 공간 |

## 로컬 실행·테스트

```bash
cd embedding
python3 -m venv .venv && . .venv/bin/activate
pip install torch==2.14.1 --index-url https://download.pytorch.org/whl/cpu
pip install -r requirements-dev.txt

pytest                                   # 가짜 백엔드: 모양·정규화·배치·오류·모델 규칙 (가중치 불필요, ~1 s)
EMBED_TEST_REAL=1 pytest -m real         # 실제 가중치: 차원·정규화·padding 배치 일관성·간단한 의미 확인
EMBED_TEST_REAL=1 EMBED_TEXT_MODEL=BAAI/bge-m3 pytest -m real

uvicorn --factory app.main:create_app --port 8000   # 처음 실행 시 HF 에서 가중치를 받는다
```

## Docker / compose

임베딩 서비스는 compose profile `rag` 라서 `--profile rag` 를 줘야 뜬다(`docker compose up -d` 는 postgres/s3 만).

```bash
docker compose --profile rag build embedding                                  # 가중치를 이미지에 포함 (런타임 다운로드 없음)
EMBED_TEXT_MODEL=BAAI/bge-m3 docker compose --profile rag build embedding     # 모델 교체 = 다시 빌드
docker compose --profile rag up -d embedding
curl http://127.0.0.1:8000/health                                             # 개발 override 가 연 루프백 주소
```

- `compose.yaml` 은 `ports` 없이 `internal: true` 네트워크(`rag-net`, Qdrant 와 공유)에만 붙인다 → 호스트에서도, 컨테이너 안에서 밖으로도 접근 불가.
  운영에서 호출하는 쪽(서버 컨테이너)은 `rag-net` 에 붙어 `http://embedding:8000` 을 쓴다.
- 개발: `compose.override.yaml`(자동 로드)이 `127.0.0.1:8000` 에만 publish 한다(서버 `EMBEDDING_URL` 기본값). internal 네트워크만으로는
  publish 가 안 돼서 개발에서는 일반 네트워크도 붙는다. override 없이 보려면 `docker compose -f compose.yaml --profile rag up -d`.
- 이미지에는 `HF_HUB_OFFLINE=1` — 구운 모델과 다른 `EMBED_*_MODEL` 을 런타임에 주면 내려받지 않고 `/health` 503 으로 실패한다.

## 지연 측정

[`bench/README.md`](bench/README.md) — 후보 모델별 CPU 지연(질의 1건, 배치 32), 마크다운 표 출력.
