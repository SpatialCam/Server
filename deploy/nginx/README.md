# deploy/nginx — TLS 종료와 경로 분리 (초안)

근거: `spatialcam-docs/design/edge/grpc_security.md` (TLS 종료 = nginx, 기기 인증 = 앱 interceptor).

| 파일 | 용도 |
|---|---|
| `spatialcam.conf` | EC2 운영 초안. 엣지 gRPC(`edge.<도메인>` → 127.0.0.1:50051, grpc_pass 만)와 대시보드(`app.<도메인>` → 127.0.0.1:8080, proxy_pass 만)를 **별도 server 블록**으로. 모르는 SNI 는 handshake 거부. limit_req 는 블록별 |
| `laptop-test.conf` | 노트북 TLS 시험(자체 서명). 엣지 세션과 같이 하는 단계 — 아래 절차 |

## 운영 체크리스트 (EC2)

- **nginx ≥ 1.25.1** (`http2 on;` 지시어. `ssl_reject_handshake` 는 ≥ 1.19.4). Ubuntu 22.04 apt 의 nginx 1.18 로는 `nginx -t` 가 실패한다 — nginx.org 공식 저장소나 공식 이미지(`nginx:stable`, 1.30.8 에서 두 conf 확인)를 쓴다.
- 엣지 `limit_conn edge_conn 10`: HTTP/2 에서는 연결이 아니라 **IP 당 동시 stream(요청) 수**다. 같은 NAT(공유기) 뒤 카메라 여러 대가 하나로 합쳐 세지므로, 한 집에 카메라가 많으면 올린다(카메라당 동시 RPC ≈ 메타 1 + 클립 1).
- 앱: gRPC `GRPC_ADDRESS` 는 기본값(127.0.0.1) 그대로, `GRPC_DEVICE_AUTH` 는 건드리지 않는다(기본 켜짐 — 끄면 loopback 이 아닌 bind 에서 기동 거부). REST 도 127.0.0.1 bind(`server.address`).
- 보안 그룹: 443(·80) 만 연다. 50051·8080 은 열지 않는다.
- `client_max_body_size 600m` 는 `spatialcam.clip.max-size`(512MB)보다 커야 한다 — 바꾸면 둘 다.
- `grpc_read_timeout`/`grpc_send_timeout` 60 s ≥ 엣지 deadline(일반 2 s, 클립 10 s).
- 로그: nginx `error_log` 를 debug 로 올리지 않는다, 앱의 `io.grpc.netty` 를 DEBUG 로 올리지 않는다 — 둘 다 헤더(x-device-secret)를 찍는다.
- 인증서 갱신: `certbot renew` (systemd timer) + `nginx -s reload`.

## 노트북 TLS 시험 (자체 서명) — 엣지 세션과 같이

목적: TLS handshake + h2(ALPN), metadata(x-camera-id / x-device-secret) 전달, UNAUTHENTICATED / PERMISSION_DENIED / RESOURCE_EXHAUSTED trailer 가 그대로 엣지에 가는지, 큰 클립(수백 MB) 스트림, upstream 이 꺼졌을 때 엣지가 UNAVAILABLE 로 받는지(nginx 502 → gRPC 14).

1. 인증서(git 제외 `.local/tls/`, 0600):
   ```bash
   mkdir -p .local/tls && cd .local/tls
   openssl req -x509 -newkey rsa:2048 -nodes -days 30 -subj "/CN=spatialcam-test-ca" -keyout ca.key -out ca.crt
   openssl req -newkey rsa:2048 -nodes -subj "/CN=localhost" -keyout server.key -out server.csr
   printf "subjectAltName=DNS:localhost,IP:127.0.0.1\n" > san.ext
   openssl x509 -req -in server.csr -CA ca.crt -CAkey ca.key -CAcreateserial -days 30 -extfile san.ext -out server.crt
   chmod 600 *.key
   ```
2. 서버: `GRPC_ADDRESS=0.0.0.0` 로 bootRun(컨테이너 안 nginx 가 붙어야 함 — 기기 인증은 켜진 채로). 개발용 카메라는 admin API 로 출고(`POST /api/admin/cameras`) 후 비밀번호를 엣지 `DEVICE_SECRET_FILE`(0600)에.
3. nginx: `docker run --rm -p 8443:8443 --add-host=host.docker.internal:host-gateway -v $PWD/deploy/nginx/laptop-test.conf:/etc/nginx/conf.d/default.conf:ro -v $PWD/.local/tls:/etc/nginx/tls:ro nginx:stable`
   - **미확인**: Docker Desktop 컨테이너에서 WSL 의 bootRun(0.0.0.0:50051)에 `host.docker.internal` 로 닿는지. 안 되면 WSL 안 native nginx 로 같은 conf 를 쓴다(upstream 을 127.0.0.1:50051 로).
4. 엣지: `GRPC_TLS=1 GRPC_TLS_CA_FILE=<.local/tls/ca.crt 경로> GRPC_TLS_SERVER_NAME=localhost`, 서버 주소 `localhost:8443`.
5. 확인: 정상 전송 / 틀린 비밀번호(UNAUTHENTICATED, 엣지 보관+긴 backoff) / 남의 camera_id(PERMISSION_DENIED, 그 레코드만 dead-letter) / 큰 클립 / bootRun 내림(UNAVAILABLE, 보관). 수치는 `[실측-MX450]` 로만 적는다.
   - **큰 클립 전송 중 upstream 조기 거부**: 수백 MB 클립을 보내는 도중 앱이 먼저 끊는 경우 — 틀린 비밀번호(헤더 시점 UNAUTHENTICATED), 남의 camera_id(클립 헤더 직후 PERMISSION_DENIED) — 가 nginx 를 거쳐도 **같은 코드**로 엣지에 가는지. nginx 가 남은 본문 때문에 502(→ 엣지 UNAVAILABLE)로 바꾸면 엣지 분류가 틀어진다(UNAUTHENTICATED 는 보관이라 같은 결과지만 PERMISSION_DENIED 가 UNAVAILABLE 이 되면 그 레코드가 영원히 재시도된다).
   - **bind 주소 표기**: 앱 기동 로그의 gRPC 주소가 `127.0.0.1` 대신 `localhost` 로 찍힐 수 있다(Spring gRPC 의 NettyAddress 가 InetAddress 를 이름으로 되돌려 쓰는 것으로 보임 — 미확인). 실제 listen 이 IPv4 loopback 인지 `ss -ltnp | grep 50051` 로 확인.
