# Server

SpatialCam 의 클라우드 백엔드. Edge 에서 들어온 이벤트/메타데이터를 받고, 영상은 MinIO, 메타는 PostgreSQL, 벡터는 Pinecone 에 저장. 모바일/웹 클라이언트에 REST 로 제공.

## 기술 스택

- Java 17, Spring Boot
- gRPC (Edge 수신)
- REST (클라이언트 제공)
- PostgreSQL (메타데이터)
- MinIO (영상 객체 스토리지)
- Pinecone (벡터 검색 / RAG)

## 사전 요구사항

- Java 17+
- Docker (의존 서비스 로컬 구동)

## 빌드 / 실행

```bash
git clone --recurse-submodules git@github.com:SpatialCam/Server.git
cd Server

# 로컬 Postgres (Infra compose 전까지 임시)
docker run -d --name spatialcam-pg -p 5432:5432 \
  -e POSTGRES_DB=spatialcam -e POSTGRES_USER=spatialcam -e POSTGRES_PASSWORD=spatialcam \
  postgres:16

./gradlew bootRun        # Flyway 가 스키마 생성 후 gRPC :50051 수신
```

환경변수: `DB_URL`, `DB_USER`, `DB_PASSWORD`, `GRPC_PORT` (기본값은 `application.properties`).

> `proto/` 는 [SpatialCam/Proto](https://github.com/SpatialCam/Proto) 를 git submodule 로 가져옴.
> 의존 서비스(Postgres, MinIO 등)는 [SpatialCam/Infra](https://github.com/SpatialCam/Infra) 의 docker-compose 사용.

## 관련 저장소

- [SpatialCam org page](https://github.com/SpatialCam) — 전체 시스템 개요
- [Proto](https://github.com/SpatialCam/Proto) — 공유 gRPC 스키마
- [Edge](https://github.com/SpatialCam/Edge) — 엣지 파이프라인
- [Infra](https://github.com/SpatialCam/Infra) — 배포/인프라
- [Docs](https://github.com/SpatialCam/Docs) — 설계 문서
