# syntax=docker/dockerfile:1
# 서버 이미지(운영은 deploy/release.sh 가 빌드해 ECR 로 — compose.prod.yaml 은 받기만 한다). 개발은 지금처럼 호스트에서 ./gradlew bootRun.
#
# 빌드 컨텍스트 = 이 레포 작업 트리(proto submodule 이 커밋의 포인터에 체크아웃돼 있어야 한다 — release.sh 가 확인) +
# 대시보드 빌드 산출물(named context "dashboard" — jar 의 static/ 에 들어가 같은 출처로 서빙된다):
#   docker build --build-context dashboard=../spatialcam-dashboard/dist -t spatialcam-server:local .
# 운영 이미지는 deploy/release.sh 가 같은 방식으로 빌드해 ECR 에 올린다(EC2 는 빌드하지 않음).

FROM eclipse-temurin:17-jdk-noble AS build
WORKDIR /src
# 1) Gradle 래퍼·빌드 스크립트만 먼저 — 의존성 층이 소스 수정과 무관하게 캐시된다
COPY gradlew settings.gradle build.gradle ./
COPY gradle ./gradle
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon --quiet dependencies > /dev/null
# 2) 계약(proto)·소스·대시보드
COPY proto ./proto
COPY src ./src
COPY --from=dashboard . /dashboard-dist
RUN test -f proto/edge_event.proto || { echo "proto/edge_event.proto missing: add the proto submodule to the build context" >&2; exit 1; }
RUN test -f /dashboard-dist/index.html || { echo "dashboard dist missing: pass --build-context dashboard=<dashboard dist>" >&2; exit 1; }
# 테스트는 여기서 돌리지 않는다(Testcontainers 는 빌드 안에서 못 띄움) — push 전에 노트북에서 전체 통과가 조건
RUN --mount=type=cache,target=/root/.gradle ./gradlew --no-daemon bootJar -PdashboardDist=/dashboard-dist \
 && cp build/libs/server-0.0.1-SNAPSHOT.jar /app.jar

FROM eclipse-temurin:17-jre-noble
# 비 root 실행
RUN groupadd --system --gid 10001 spatialcam && useradd --system --uid 10001 --gid spatialcam --no-create-home spatialcam
COPY --from=build /app.jar /app/app.jar
USER spatialcam
WORKDIR /app
# 힙 = 컨테이너 한도(compose mem_limit 3g)의 60% ≈ 1.8 GB. 직접 메모리(Netty gRPC·클립 스트림 버퍼)는 256 MB 로 상한을 두어
# 힙 + 직접 + 메타스페이스·스레드가 한도 안에 들게 한다(넘으면 커널 OOM kill 보다 JVM OOM → 종료 → restart 가 낫다)
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=60 -XX:MaxDirectMemorySize=256m -XX:+ExitOnOutOfMemoryError"
EXPOSE 8080 50051
# 앱 포트가 열렸는지만 본다(actuator 는 별도 management 포트 8081 — EXPOSE 하지 않는다). 앱 기동 실패는 프로세스 종료로 드러난다
HEALTHCHECK --interval=10s --timeout=3s --start-period=60s --retries=3 \
  CMD bash -c '</dev/tcp/127.0.0.1/8080' || exit 1
ENTRYPOINT ["java", "-jar", "/app/app.jar"]
