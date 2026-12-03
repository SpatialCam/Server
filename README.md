# Server

SpatialCam 의 클라우드 백엔드. Edge 에서 들어온 이벤트/메타데이터를 받고, 영상은 S3 호환 오브젝트 스토리지(로컬 MinIO), 메타와 Re-ID 벡터는 PostgreSQL 에 저장한다.
자연어 검색 벡터는 self-hosted Qdrant 에 두는 파생 인덱스다(Postgres + S3 로 언제든 재구축). 웹 대시보드에 REST 로 제공.

## 기술 스택

- Java 17, Spring Boot
- gRPC (Edge 수신)
- REST (클라이언트 제공)
- PostgreSQL (메타데이터, **Re-ID 벡터** — 서버는 키로 꺼내기만 하고 근접 검색하지 않는다. 프로필 version 과 한 트랜잭션)
- S3 호환 오브젝트 스토리지 (영상 클립·대표 프레임) — 서버는 S3 API(AWS SDK v2)만 사용, 로컬은 MinIO
- Qdrant, self-hosted (자연어 검색 벡터 / RAG — 원본은 Postgres, Qdrant 는 재구축 가능한 파생 인덱스) — RAG 6-1 에서 추가
- Python 임베딩 서비스 (`embedding/`, FastAPI — 텍스트·CLIP 벡터)

벡터 저장소 결정 근거: Docs `design/server/rag_design.md` 2절 (Pinecone 원안 대신 Qdrant, Re-ID 벡터는 Postgres 유지).

## 사전 요구사항

- Java 17+
- Docker (의존 서비스 로컬 구동)

## 빌드 / 실행

```bash
git clone --recurse-submodules git@github.com:SpatialCam/Server.git
cd Server

docker compose up -d     # Postgres :5432 + MinIO(S3) :9000 (객체 브라우저 :9001)
./gradlew bootRun        # Flyway 스키마 생성 → gRPC :50051 수신. 버킷은 첫 사용 시 자동 생성
./gradlew test           # Testcontainers 가 Postgres/MinIO 를 따로 띄움 (Docker 필요)
```

compose 의 포트(5432·9000·9001)는 모두 `127.0.0.1` 에만 열린다 — 개발 기본 계정이라 같은 Wi-Fi 의 다른 기기가 DB·스토리지에 붙지 못하게.
휴대폰 등 다른 기기에서 대시보드의 사진·클립(presigned URL)을 열려면 `S3_PUBLIC_ENDPOINT=http://<노트북 IP>:9000` 만으로는 안 되고,
`-f` 로 덧붙이는 로컬 override 파일(커밋하지 않음 — `compose.override.yaml` 은 레포 파일이라 고치지 않는다)로 9000 을 따로 publish 해야 한다(그 동안은 같은 네트워크의 모든 기기에 열린다 — 필요할 때만).

### RAG 임베딩 서비스·Qdrant (profile `rag`)

```bash
docker compose --profile rag up -d     # + embedding + qdrant (embedding 첫 실행 시 이미지 빌드: 가중치 포함, 수 분 · 약 3.9 GB)
docker compose --profile rag down      # rag 서비스까지 정지
RAG_ENABLED=true ./gradlew bootRun     # 서버 쪽 RAG 는 기본 꺼짐(spatialcam.rag.enabled=false)
```

- 기본 `compose.yaml` 은 embedding·qdrant 를 **내부망(`rag-net`, internal)에만** 둔다 — 호스트 포트 없음.
- 개발용 `compose.override.yaml`(자동 로드)이 `127.0.0.1:8000`(embedding)·`127.0.0.1:6333`(Qdrant REST)에만 publish 한다
  → 호스트에서 실행한 서버가 `EMBEDDING_URL` / `QDRANT_URL` 기본값으로 호출. Qdrant gRPC(6334)는 쓰지 않아 열지 않는다.
- 운영은 서버도 compose 내부망에 붙여 `EMBEDDING_URL=http://embedding:8000`, `QDRANT_URL=http://qdrant:6333` 으로 부르고
  override 는 쓰지 않는다. `QDRANT_API_KEY` 는 compose(Qdrant)와 서버가 같은 값을 읽는다 — 운영은 반드시 환경변수로 덮는다.
- RAG 가 꺼져 있거나 의존 서비스가 없어도 서버는 기동하고 이벤트 수신은 정상이다(Qdrant 는 파생 인덱스).
- 모델·API·테스트: [`embedding/README.md`](embedding/README.md). 평가 세트: [`eval/rag/README.md`](eval/rag/README.md).

환경변수 (기본값은 `application.properties`):

| 변수 | 기본값 |
|---|---|
| `DB_URL` / `DB_USER` / `DB_PASSWORD` | `jdbc:postgresql://localhost:5432/spatialcam` / `spatialcam` / `spatialcam` |
| `S3_ENDPOINT` / `S3_ACCESS_KEY` / `S3_SECRET_KEY` / `S3_BUCKET` | `http://localhost:9000` / `spatialcam` / `spatialcam-secret` / `spatialcam` (로컬 MinIO) |
| `S3_REGION` / `S3_PATH_STYLE` / `S3_PUBLIC_ENDPOINT` | 비움(endpoint 있으면 us-east-1, AWS 모드는 필수 — 비면 기동 실패) / 비움(endpoint 있으면 true, 없으면 false) / 비움(= endpoint) |

**AWS S3**(배포): `S3_ENDPOINT=`·`S3_ACCESS_KEY=`·`S3_SECRET_KEY=`·`S3_PUBLIC_ENDPOINT=` 를 **빈 값으로** 두고 `S3_REGION`·`S3_BUCKET` 을 준다 →
리전 기본 엔드포인트 + 가상 호스트 + **인스턴스 역할**(SDK 기본 공급자 체인, IMDSv2). 이 모드에서 정적 키가 있으면 기동 실패한다 — 키 변수를
빼먹으면 위 개발 기본값이 들어오므로 역시 실패(의도된 안전장치). 서명 링크·CSP 출처는 `https://<버킷>.s3.<리전>.amazonaws.com`.
| `GRPC_PORT` | `50051` |
| `SERVER_ADDRESS` | `127.0.0.1` (REST bind. 로컬 클라이언트 — vite proxy·curl — 는 `localhost` 대신 **`127.0.0.1`** 로: `localhost` 가 `::1` 로 먼저 풀리면 닿지 않는다. 같은 와이파이의 폰 데모·컨테이너 안에서는 `0.0.0.0`) |
| `TRUSTED_PROXIES` | loopback 만 (X-Forwarded-For·gRPC x-real-ip 를 믿을 peer 의 정규식 — 실패 시도 제한의 클라이언트 IP, 기기 인증 실패 로그의 peer. 운영 컨테이너는 nginx 가 들어오는 docker 게이트웨이. 앱 포트는 공개 인터페이스에 publish 하지 않는다. 정규식 또는 CIDR 목록(`/` 가 있으면 CIDR — Tomcat 규칙), 빈 값 = 아무 프록시도 믿지 않음. gRPC 도 같은 규칙) |
| `RAG_ENABLED` | `false` (자연어 검색·인덱싱. 꺼져 있으면 `/api/search` = 503) |
| `EMBEDDING_URL` | `http://127.0.0.1:8000` (개발 override 주소. 운영은 `http://embedding:8000`) |
| `QDRANT_URL` / `QDRANT_API_KEY` | `http://127.0.0.1:6333` / 개발 기본값 (운영은 `http://qdrant:6333` + 환경변수 key) |
| `RAG_EVAL_MODE` | `false` (평가 서버에서만 `true` — `/api/search` 의 `referenceTime` 허용) |

### S3 이미지 고정

공식 `minio/minio` 이미지는 2026-09 Docker Hub 에서 삭제됐다. `compose.yaml` 은 Chainguard 가 소스로 빌드하는
`cgr.dev/chainguard/minio` 를 쓰는데, 무료로는 `latest` 태그만 있다. 처음 받은 뒤 digest 로 고정한다:

```bash
docker pull cgr.dev/chainguard/minio:latest
docker inspect --format '{{index .RepoDigests 0}}' cgr.dev/chainguard/minio:latest
# 출력(cgr.dev/chainguard/minio@sha256:...)을 compose.yaml 의 image: 에 넣는다
```

> `proto/` 는 [SpatialCam/Proto](https://github.com/SpatialCam/Proto) 를 git submodule 로 가져옴.
> 로컬 의존 서비스는 이 레포의 `compose.yaml`. 배포 구성은 [SpatialCam/Infra](https://github.com/SpatialCam/Infra) 로 옮길 예정.

## 관련 저장소

- [SpatialCam org page](https://github.com/SpatialCam) — 전체 시스템 개요
- [Proto](https://github.com/SpatialCam/Proto) — 공유 gRPC 스키마
- [Edge](https://github.com/SpatialCam/Edge) — 엣지 파이프라인
- [Infra](https://github.com/SpatialCam/Infra) — 배포/인프라
- [Docs](https://github.com/SpatialCam/Docs) — 설계 문서