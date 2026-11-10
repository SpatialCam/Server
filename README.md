# Server

SpatialCam 의 클라우드 백엔드. Edge 에서 들어온 이벤트/메타데이터를 받고, 영상은 S3 호환 오브젝트 스토리지(로컬 MinIO), 메타는 PostgreSQL, 벡터는 Pinecone 에 저장. 모바일/웹 클라이언트에 REST 로 제공.

## 기술 스택

- Java 17, Spring Boot
- gRPC (Edge 수신)
- REST (클라이언트 제공)
- PostgreSQL (메타데이터)
- S3 호환 오브젝트 스토리지 (영상 클립·대표 프레임) — 서버는 S3 API(AWS SDK v2)만 사용, 로컬은 MinIO
- Pinecone (벡터 검색 / RAG)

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

환경변수 (기본값은 `application.properties`):

| 변수 | 기본값 |
|---|---|
| `DB_URL` / `DB_USER` / `DB_PASSWORD` | `jdbc:postgresql://localhost:5432/spatialcam` / `spatialcam` / `spatialcam` |
| `S3_ENDPOINT` / `S3_ACCESS_KEY` / `S3_SECRET_KEY` / `S3_BUCKET` | `http://localhost:9000` / `spatialcam` / `spatialcam-secret` / `spatialcam` |
| `GRPC_PORT` | `50051` |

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