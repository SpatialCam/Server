# deploy/nginx — TLS 종료와 경로 분리

근거: `spatialcam-docs/design/edge/grpc_security.md` (TLS 종료 = nginx, 기기 인증 = 앱 interceptor).

| 파일 | 용도 |
|---|---|
| `prod/spatialcam.conf` | EC2 운영. 엣지 gRPC(`edge.spatialcam.site` → 127.0.0.1:50051, grpc_pass 만)와 대시보드(`app.spatialcam.site` → 127.0.0.1:8080, proxy_pass 만)를 **별도 server 블록**으로. 모르는 SNI 는 handshake 거부. limit_req 는 블록별, nginx 의 429 는 앱과 같은 problem+json + Retry-After. 인증서 1장(`live/spatialcam.site`, SAN 2개) |
| `bootstrap/acme-http.conf` | 첫 인증서 발급용 80 전용(ACME webroot 만, 앱 경로 없음). `compose.prod.yaml` 의 nginx 는 디렉터리를 conf.d 로 마운트한다 — `NGINX_CONF_DIR` 로 둘 중 하나(`deploy/RUNBOOK.md` 5절) |
| `laptop-test.conf` | 노트북 TLS 통합 시험(자체 서명). 운영과 같은 구조(기본 + edge + app 블록)를 `edge.localhost`/`app.localhost`:8443 으로 — 아래 절차 |

## 운영 체크리스트 (EC2)

- **nginx ≥ 1.25.1** (`http2 on;` 지시어. `ssl_reject_handshake` 는 ≥ 1.19.4). Ubuntu apt 의 nginx(22.04 1.18, 24.04 1.24)로는 안 된다 — `compose.prod.yaml` 이 공식 이미지 `nginx:1.30.8@sha256:7559…`(노트북 시험의 `nginx:stable` 과 같은 digest, `prod`·`bootstrap` 둘 다 `nginx -t` 확인)를 host network 로 띄운다.
- 엣지 `limit_conn edge_conn 10`: HTTP/2 에서는 연결이 아니라 **IP 당 동시 stream(요청) 수**다. 같은 NAT(공유기) 뒤 카메라 여러 대가 하나로 합쳐 세지므로, 한 집에 카메라가 많으면 올린다(카메라당 동시 RPC ≈ 메타 1 + 클립 1).
- 앱(컨테이너): 컨테이너 안에서 0.0.0.0 bind + 호스트 127.0.0.1 에만 publish + `TRUSTED_PROXIES` 에 app-net 게이트웨이 — 셋이 한 묶음(`compose.prod.yaml` 머리 주석). nginx 의 연결은 게이트웨이 주소로 들어오므로 X-Forwarded-For(HTTP)와 x-real-ip(gRPC 기기 인증 실패 로그)를 그 패턴으로 믿는다. `GRPC_DEVICE_AUTH` 는 건드리지 않는다(기본 켜짐 — 끄면 loopback 이 아닌 bind 에서 기동 거부).
- 대시보드 블록은 `X-Forwarded-For $remote_addr` 로 **덮어쓴다**(클라이언트가 보낸 값은 버림).
- 대시보드 블록 빈도 제한(IP 당, 넘으면 problem+json 429 + Retry-After):

  | 존 | 경로 | 값 | 근거 |
  |---|---|---|---|
  | `auth_req` | 로그인·가입·비밀번호 찾기·재설정 | 10 r/m, burst 15 | 거친 홍수만. 본 방어선은 앱의 실패 시도 잠금(쌍 5·IP 30 → 15분) |
  | `search_req` | `/api/search`(정확 일치, 메서드 무관) | **[잠정]** 10 r/s, burst 20 | 임베딩·Qdrant 를 쓰는 비싼 경로. 6-4 k6 포화 지점으로 확정(`eval/load/README.md`) |
  | `api_req` | 나머지 `/api/`(SSE 는 burst 20) | 30 r/s, burst 60 | 화면 로드·폴링 |

  시험(nginx 1.30.8, 가짜 upstream): 검색 60개 동시 → 200 22·429 38, 3 s 뒤 회복, 다른 API·`/api/search/status` 는 영향 없음; 로그인 16번째까지 통과, 17번째부터 429.
- 보안 그룹: 443(·80) 만 연다. 50051·8080 은 열지 않는다.
- `client_max_body_size 600m` 는 `spatialcam.clip.max-size`(512MB)보다 커야 한다 — 바꾸면 둘 다.
- `grpc_read_timeout`/`grpc_send_timeout` 60 s ≥ 엣지 deadline(일반 2 s, 클립 10 s).
- edge 블록의 `error_page 502 503 504 / 429` → trailers-only grpc-status(14 / 8)는 지우지 않는다 — 없으면 앱 재시작·과부하 때 클립이 dead-letter 된다(아래 절).
  edge 블록에 `deny`·`auth_*`·`return 403` 을 넣지 않는다(403 → 메타 7 = dead-letter. 클립은 엣지 분류 덕에 보관되지만 메타는 잃는다).
- 로그: nginx `error_log` 를 debug 로 올리지 않는다, 앱의 `io.grpc.netty` 를 DEBUG 로 올리지 않는다 — 둘 다 헤더(x-device-secret)를 찍는다.
- 인증서 갱신: 호스트 certbot(systemd timer) + deploy hook `docker compose -f <절대 경로>/compose.prod.yaml exec -T nginx nginx -s reload`(`deploy/RUNBOOK.md` 5절).
- 접근 로그: `/dev/stdout` → 컨테이너 로그(json-file 10m×3 회전). 컨테이너 쓰기 층에 파일로 쌓지 않는다.

## nginx 가 직접 만드는 오류와 엣지 분류 (`error_page` → gRPC trailers-only)

엣지 클립 업로드는 client-streaming 이다. nginx 가 **grpc-status 없이** 오류(502·503·504·429·403·404·400·500·413)를 직접 내면, 본문이
남은 스트림이라 응답 뒤에 RST_STREAM(NO_ERROR)이 따라가고, 엣지 gRPC(1.30)는 HTTP 코드와 관계없이 **13 INTERNAL(→ dead-letter)** 로
보고한다. unary(메타)는 본문을 다 보낸 뒤라 HTTP → gRPC 매핑(502→14, 403→7, 404→12, 400→13, 500→2)이 그대로 된다.
그래서 edge 블록은 **일시 오류만** trailers-only 응답(`204` + `grpc-status` 헤더)으로 바꾼다 — gRPC 는 HTTP status 보다 grpc-status 를 우선한다.

| nginx 가 내는 경우 | 메타(unary), 수정 없음 → `error_page` 적용 | 클립(stream), 수정 없음 | 클립, `error_page` 적용 |
|---|---|---|---|
| upstream 꺼짐·timeout (502/504) | 14 → 14 보관 | **13 dead** | 14 보관 |
| limit_conn (503) | 14 → 14 보관 | **13 dead** | 14 보관 |
| limit_req (429) | 14 → 8 보관 | **13 dead** | 8 보관 |
| 403 / 404 / 400 / 500 / 413 | 7 / 12 / 13 / 2 / (메타는 작아 통과) — 전부 dead, 바꾸지 않음 | **13 dead** | 바꾸지 않음 — 이 설정이 그런 코드를 내지 않는지 시스템 테스트로 본다 |

근거: 노트북 TLS 시험(2026-12-01) [실측-MX450] — 앱 재시작 1분 40초 동안 클립 29개 dead(수정 전), 오류 주입 블록에서 수정 전·후 비교.
표의 "13 dead" 는 엣지 `feat/grpc-auth` efee38f 기준이다. 엣지 `15feb65` 부터는 클립 경로의 13 을 일시 장애로 보고 보관·재시도한다 —
설정 실수(403 deny·경로 오타 404·크기 제한 413)에도 클립은 남는다. 두 방어선은 각각 따로 확인했다: 앱 60 s 다운에서 nginx 수정 + 엣지 분류 →
클립 transient 25·dead 0, nginx 수정 없이 엣지 분류만 → 클립 13 이 23건 왔지만 dead 0 (같은 시험 R5·R6). 메타 경로는 바꾸지 않았다(403/404/400/500 이면 그 이벤트는 dead).
엣지가 클립의 13 을 일시 장애로 보는 전제는 **앱(서버)이 INTERNAL 을 내지 않는다**는 것이다 — 서버의 결정적 실패는 UNKNOWN(엣지 dead-letter),
일시 장애는 UNAVAILABLE 로 낸다(`ClipUploadObserver`, `TransientStorageExceptionHandler`). 남는 예외: grpc-java 자체가 요청 역직렬화 실패에
INTERNAL 을 쓴다 — 엣지가 깨진 메시지를 보내는 결함에서만 생기고, 그때는 그 클립이 재시도로 남는다.
`nginx -s reload` 는 기존 h2 연결을 닫는데, 엣지는 이것을 14 "Socket closed" 로 받아 보관한다(같은 시험).

## 노트북 TLS 시험 (자체 서명) — 엣지 세션과 같이

목적: TLS + h2(ALPN), metadata 전달, 상태 코드가 nginx 를 거쳐도 그대로 엣지에 가는지(큰 클립 도중 조기 거부 포함), upstream 꺼짐·과부하,
nginx 가 직접 내는 코드, edge/app 블록 분리(교차 자격 증명), 대시보드(REST·SSE)가 같은 nginx 에서 동작하는지. 수치는 `[실측-MX450]` 로만 적는다.

| 항목 | 값 |
|---|---|
| nginx | Docker `nginx:stable`(1.30.8), `-p 127.0.0.1:8443:8443` 만 (WSL mirrored 네트워킹에서 0.0.0.0 은 LAN 노출) |
| 이름 | `edge.localhost`(엣지), `app.localhost`(대시보드) — 같은 8443, SNI/Host 로 블록 분리 |
| 앱 | 기본값 그대로(`GRPC_ADDRESS=127.0.0.1`, 기기 인증 켬, reflection 끔) + `SERVER_ADDRESS=127.0.0.1`. Docker Desktop 컨테이너는 `host.docker.internal` 로 WSL 의 127.0.0.1 bind 에 닿는다(실측) 앱을 호스트에서 `bootRun` 할 때 기준 — 앱도 `compose.prod.yaml` 컨테이너로 띄우면 peer 가 docker 게이트웨이가 되므로 `TRUSTED_PROXIES` 에 그 게이트웨이를 loopback 과 함께 넣는다 |
| 엣지 | `GRPC_SERVER_ADDRESS=127.0.0.1:8443 GRPC_TLS=1 GRPC_TLS_CA_FILE=<절대 경로>/.local/tls/ca.crt GRPC_TLS_SERVER_NAME=edge.localhost` — override 가 SNI·인증서 검증·`:authority` 셋 다에 쓰인다(nginx 로그로 확인) |

1. 인증서(git 제외 `.local/tls/`, 키 0600):
   ```bash
   mkdir -p .local/tls && cd .local/tls && umask 077
   openssl req -x509 -newkey rsa:2048 -nodes -days 30 -subj "/CN=spatialcam-test-ca" \
     -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign" -keyout ca.key -out ca.crt
   openssl req -newkey rsa:2048 -nodes -subj "/CN=edge.localhost" -keyout server.key -out server.csr
   printf "basicConstraints=CA:FALSE\nkeyUsage=critical,digitalSignature,keyEncipherment\nextendedKeyUsage=serverAuth\nsubjectAltName=DNS:edge.localhost,DNS:app.localhost\n" > san.ext
   openssl x509 -req -in server.csr -CA ca.crt -CAkey ca.key -CAcreateserial -days 30 -extfile san.ext -out server.crt
   chmod 644 ca.crt server.crt
   ```
2. 서버: `docker compose up -d postgres s3`, 시험 전용 DB(예: `spatialcam_tlstest`)·버킷(`S3_BUCKET`)을 따로 — 거부·대량 probe·큰 클립이 개발 DB 에 섞이지 않게.
   메모리를 아끼려면 `./gradlew bootJar && ./gradlew --stop` 후 `java -Xmx1g -jar build/libs/server-0.0.1-SNAPSHOT.jar`(작업 디렉터리는 레포 루트).
   `JWT_SECRET` 을 고정해 두면 앱 재시작 시험 뒤에도 브라우저 로그인이 유지된다.
   카메라 출고: `POST /api/admin/cameras` → 비밀번호를 엣지 `DEVICE_SECRET_FILE`(0600, 엣지 실행 사용자 소유)에. 비밀번호는 argv·로그에 남기지 않는다.
3. nginx:
   ```bash
   docker run -d --name sc-tls-nginx -p 127.0.0.1:8443:8443 --add-host=host.docker.internal:host-gateway \
     -v $PWD/deploy/nginx/laptop-test.conf:/etc/nginx/conf.d/default.conf:ro -v $PWD/.local/tls:/etc/nginx/tls:ro nginx:stable
   docker logs -f sc-tls-nginx     # access 로그(stdout): server_name, sni, host, status, grpc-status(h=헤더 / t=trailer), req_len
   ```
   확인: `openssl s_client -connect 127.0.0.1:8443 -servername edge.localhost -alpn h2 -CAfile .local/tls/ca.crt` → `ALPN protocol: h2`, `Verify return code: 0`.
   SNI 없이·모르는 이름 → alert 112(unrecognized name). `ss -ltnp | grep -E ':(50051|8080)\b'` → `[::ffff:127.0.0.1]` 만.
4. 브라우저: `https://app.localhost:8443`(Windows Chrome·Edge 는 hosts 없이 해석, 자체 서명 경고는 통과). curl 은 `--resolve app.localhost:8443:127.0.0.1 --cacert .local/tls/ca.crt`.
5. 시험 항목(2026-12-01 결과, 엣지 `feat/grpc-auth` + 서버 `bc8fbb6`):
   - 정상 전송(dog1): 이벤트·클립 전부 저장, `last_seen_at` 갱신, SSE 로 즉시 표시.
   - 틀린 비밀번호(시작부터 / 실행 중 서버에서 hash 교체 → 복구): 이벤트·클립 보관, dead 0, 복구 후 배출. hash 를 바꾸면 서버 캐시가 즉시 반영(TTL 대기 없음).
   - 남의 camera_id(본문): 7, 그 레코드만 dead.
   - **큰 클립 도중 조기 거부**(64 MB·300 MB): 틀린 비밀번호 16, 남의 camera_id 7 이 nginx 를 거쳐도 그대로 — nginx 도 약 1 MB 이내에서 본문 수신을 멈춘다(`req_len`).
   - upstream(앱) 내림: `error_page` 없이는 클립 dead(위 표) → 수정 후 14 보관.
   - 과부하: 순차 200건은 거절 없이 약 10 r/s 로 늦춰짐(nodelay 없음). 병렬 홍수는 16·8(서버 bcrypt 상한) 만, 13·2 없음.
   - nginx 가 직접 내는 코드: 별도 포트의 오류 주입 server 블록(`.local` 에 둔다, 커밋 안 함)에서 `return 403` 등으로 — 결과는 위 표.
   - 교차: app 블록 + 기기 헤더 → 401, edge 블록 + 사용자 JWT·쿠키 → 16, edge 블록 REST 경로 → nginx 404(upstream 미도달), 모르는 Host → 444.
     SNI=edge + Host=app 은 Host 기준으로 app 블록이 처리한다(421 아님) — 경계는 Host, 자격 증명은 섞이지 않는다.
   - 로그인 계열 limit: 빠른 로그인 7번째부터 429. `/api/auth/me` 는 제한 대상 아님.
   - 끝에 로그 전체에서 비밀번호 문자열 grep → 0건.
   - 노트북 한계: Docker 경로라 앱이 보는 peer 가 Docker 게이트웨이(172.17.0.1)여서 `X-Real-IP` 는 믿지 않는다(EC2 의 native nginx 는 127.0.0.1).
     nginx → 앱 홉이 Docker Desktop 포워딩을 지나 요청당 수십 ms 가 더 든다 — 이 시험의 지연을 EC2 TLS 비용으로 쓰지 않는다.
