# EC2 배포 런북 (spatialcam.site)

사용자가 SSH 로 실행한다. 명령은 그대로 붙여 넣되 **비밀값은 화면·로그·채팅·명령 인자에 내지 않는다**(파일 편집기로 `.env` 에만).
구성 설명은 `compose.prod.yaml` 머리 주석, nginx 세부는 `deploy/nginx/README.md`.

| 항목 | 값 |
|---|---|
| 인스턴스 | Ubuntu 24.04 x86_64, m7i.large, gp3 40 GB 암호화, IMDSv2 필수 + **hop limit 2**, 역할 `spatialcam-server-role`(버킷 하나 Get/Put/Delete/List) |
| 보안 그룹 | 443·80 = 전체, 22 = 내 IP/32. 8080·50051·5432·6333·8000 은 열지 않는다 |
| 이름 | `app.spatialcam.site`(대시보드), `edge.spatialcam.site`(엣지 gRPC) → EIP, Cloudflare **DNS only(회색 구름)** |
| 인증서 | Let's Encrypt 1장, SAN 2개, `--cert-name spatialcam.site` → `/etc/letsencrypt/live/spatialcam.site/` |
| 배치 | `/home/ubuntu/spatialcam/spatialcam-server`(이 레포) + `/home/ubuntu/spatialcam/spatialcam-dashboard/dist`, 배포 기록 `/home/ubuntu/spatialcam/DEPLOYED` |
| 컨테이너 이름 | `spatialcam-prod-<서비스>-1` (compose 프로젝트 `spatialcam-prod`) |

**하지 않는 것**
- `docker compose ... down -v` — 볼륨(pgdata·qdrantdata = 계정·이벤트·벡터 전부)이 지워진다. 내릴 때는 `down` 만.
- `.env`·compose 에 `AWS_ACCESS_KEY_ID` 등 `AWS_*` 를 두지 않는다 — SDK 기본 체인이 인스턴스 역할보다 환경 변수를 먼저 집는다.
- `.env` 값에 `$` 를 쓰지 않는다(compose 가 변수로 해석). nginx `error_log` 를 debug 로, 앱 `io.grpc.netty` 를 DEBUG 로 올리지 않는다(기기 비밀번호 헤더가 찍힌다).
- 묶음을 기존 폴더 위에 그냥 `tar -x` 하지 않는다 — 지운·이름 바뀐 파일이 남아 옛 클래스·Flyway·nginx conf 가 섞인다(2절의 rsync 로만).
- `ufw` 를 켜지 않는다 — Docker 가 iptables 로 ufw 를 우회해 "막힌 줄 알았던 포트" 가 생긴다. 기준은 보안 그룹 + 127.0.0.1 publish.

---

## 1. 호스트 준비 (처음 한 번)

```bash
# Docker Engine + compose plugin (docker.com 공식 저장소), certbot, AWS CLI(백업 업로드 — 인스턴스 역할로, 키 없이)
sudo apt-get update && sudo apt-get install -y ca-certificates curl rsync
sudo install -m 0755 -d /etc/apt/keyrings
sudo curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/ubuntu $(. /etc/os-release && echo "$VERSION_CODENAME") stable" \
  | sudo tee /etc/apt/sources.list.d/docker.list > /dev/null
sudo apt-get update && sudo apt-get install -y docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin certbot
sudo snap install aws-cli --classic
sudo usermod -aG docker ubuntu        # 다시 로그인해야 적용

# swap 2 GB (메모리 한도 합이 8 GB 에 가깝다 — OOM 완충)
sudo fallocate -l 2G /swapfile && sudo chmod 600 /swapfile && sudo mkswap /swapfile && sudo swapon /swapfile
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab

sudo mkdir -p /var/www/certbot
mkdir -p ~/spatialcam/spatialcam-server ~/spatialcam/spatialcam-dashboard/dist ~/spatialcam/incoming ~/backups
```

## 2. 소스 묶음 (노트북 → EC2)

EC2 에 GitHub 자격 증명을 두지 않는다. 서버 커밋 + **그 커밋이 가리키는** proto + 깨끗한 트리에서 빌드한 대시보드 dist 를 묶는다.

```bash
# 노트북 (grad-project/ 에서)
S=spatialcam-server; DSH=spatialcam-dashboard
test -z "$(git -C $S status --porcelain)" || echo "서버 작업 트리가 깨끗하지 않다 — 커밋된 것만 묶인다"
SHA=$(git -C $S rev-parse --short HEAD)
PROTO=$(git -C $S rev-parse HEAD:proto)                  # 서버 커밋이 가리키는 proto 커밋(작업 트리의 submodule 이 아니라)
DSHA=$(git -C $DSH rev-parse --short HEAD)
# 한 단계라도 실패하면(대시보드 트리가 더러움, npm 빌드 실패, archive 실패) 그 뒤를 하지 않는다 — 반쯤 만든 묶음을 보내지 않게
( set -e
  test -z "$(git -C $DSH status --porcelain)" || { echo "대시보드 트리가 깨끗하지 않다 — 멈춤" >&2; exit 1; }
  (cd $DSH && npm ci && npm run build)                   # 깨끗한 트리에서 새로 빌드한 dist 만 보낸다
  git -C $S archive --format=tar --prefix=spatialcam-server/ HEAD > /tmp/sc-$SHA.tar
  git -C $S/proto archive --format=tar --prefix=spatialcam-server/proto/ "$PROTO" > /tmp/sc-proto-$SHA.tar
  tar -cf /tmp/sc-dash-$DSHA.tar $DSH/dist
  scp -i ~/.ssh/<키>.pem /tmp/sc-$SHA.tar /tmp/sc-proto-$SHA.tar /tmp/sc-dash-$DSHA.tar ubuntu@<EIP>:~/spatialcam/incoming/
  echo "sent server=$SHA proto=$PROTO dashboard=$DSHA"
)
```

```bash
# EC2 — 빈 스테이징에 풀고, 묶음이 온전한지 확인된 경우에만 rsync --delete 로 맞춘다(.env 는 묶음에 없으므로 제외해 보존).
# 전부 한 subshell(set -e) — scp 가 잘려 tar 가 실패하거나 핵심 파일이 없으면 rsync 까지 가지 않는다(--delete 가 운영 파일을 지우지 않게)
SHA=<서버 해시>; PROTO=<proto 해시>; DSHA=<대시보드 해시>
( set -e
  cd ~/spatialcam/incoming && rm -rf stage && mkdir stage
  tar -xf sc-$SHA.tar -C stage
  tar -xf sc-proto-$SHA.tar -C stage
  tar -xf sc-dash-$DSHA.tar -C stage
  for f in spatialcam-server/compose.prod.yaml spatialcam-server/Dockerfile spatialcam-server/build.gradle \
           spatialcam-server/settings.gradle spatialcam-server/proto/edge_event.proto \
           spatialcam-server/deploy/nginx/prod/spatialcam.conf spatialcam-server/deploy/nginx/bootstrap/acme-http.conf \
           spatialcam-dashboard/dist/index.html; do
    test -s "stage/$f" || { echo "묶음에 $f 없음 — 멈춤" >&2; exit 1; }
  done
  rsync -a --delete --exclude=/.env stage/spatialcam-server/ ~/spatialcam/spatialcam-server/
  rsync -a --delete stage/spatialcam-dashboard/dist/ ~/spatialcam/spatialcam-dashboard/dist/
  echo "$(date -u +%FT%TZ) server=$SHA proto=$PROTO dashboard=$DSHA" >> ~/spatialcam/DEPLOYED
  rm -rf stage
  echo synced
)
```
`deploy/nginx/prod` 디렉터리는 nginx 컨테이너의 bind mount 원본이다 — rsync 는 디렉터리를 두고 파일만 바꾸므로 마운트가 유지된다.
nginx 설정이 바뀌었으면 8절 마지막 줄(nginx -t → reload).

## 3. `.env` (처음 한 번)

```bash
cd ~/spatialcam/spatialcam-server
cp .env.example .env && chmod 600 .env
nano .env    # DB_PASSWORD·JWT_SECRET·ADMIN_PASSWORD·QDRANT_API_KEY 는 `openssl rand -base64 48` 출력을 편집기에 붙여 넣는다
             # S3_BUCKET = U5 버킷 이름, S3_REGION=ap-northeast-2, 빈 S3_* 넷은 지우지 않는다, RAG_EVAL_MODE=false
```

사본은 비밀번호 관리자에만. `JWT_SECRET`·`DB_PASSWORD` 는 한 번 정하면 바꾸지 않는다(토큰 무효·DB 볼륨 비밀번호 불일치).

## 4. 빌드·기동 (nginx 빼고)

```bash
cd ~/spatialcam/spatialcam-server
docker compose -f compose.prod.yaml build            # 첫 빌드: 임베딩 가중치 다운로드 포함 [추정 15–25분]
docker compose -f compose.prod.yaml up -d postgres qdrant embedding server
docker compose -f compose.prod.yaml ps               # server healthy 까지 ≈ 20 s(노트북 실측 18 s) + 임베딩 모델 적재
docker builder prune -f                              # 디스크 정리 — Gradle 의존성 캐시(빌드 캐시 마운트)도 지워져 다음 빌드가 다시 받는다
```

확인:
```bash
sudo ss -ltnp | grep -E ':(8080|50051|5432|6333|8000) '        # 8080·50051 만, 둘 다 127.0.0.1
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8080/api/auth/me     # 401 = 살아 있음
docker compose -f compose.prod.yaml logs server | grep -E 'object storage|Started|eval|ERROR'
#   object storage: AWS S3 regional endpoint region=ap-northeast-2 bucket='…' credentials=default provider chain path-style=false
#   ERROR·"bucket missing"·"cannot sign" 없음, eval-mode WARN 없음
docker stats --no-stream      # 메모리: server < 3g, embedding < 2g(한도는 [계산] — 넘으면 오케스트레이터에 보고), postgres·qdrant < 1g
```

클라이언트 IP 묶음(docker-proxy → 게이트웨이를 믿는지) — 호스트에서 가짜 주소 둘로:
```bash
for i in 1 2 3 4 5 6; do curl -s -o /dev/null -w '%{http_code} ' -H 'X-Forwarded-For: 198.51.100.7' -H 'Content-Type: application/json' \
  -d '{"username":"nobody-ipcheck","password":"wrong"}' http://127.0.0.1:8080/api/auth/login; done; echo      # 401 ×5, 429
curl -s -o /dev/null -w '%{http_code}\n' -H 'X-Forwarded-For: 198.51.100.8' -H 'Content-Type: application/json' \
  -d '{"username":"nobody-ipcheck","password":"wrong"}' http://127.0.0.1:8080/api/auth/login                   # 401
```
두 번째가 429 면 앱이 X-Forwarded-For 를 믿지 않는 것(모든 클라이언트가 게이트웨이 IP 하나) — `TRUSTED_PROXIES`·app-net 게이트웨이 확인.
(노트북에서 같은 시험: 429 → 401 [실측-노트북]. 잠금은 15분 뒤 풀린다.)

## 5. TLS 첫 발급 → 운영 nginx

```bash
cd ~/spatialcam/spatialcam-server
# 5-1. 80 전용 설정으로 nginx (앱으로 가는 경로 없음)
NGINX_CONF_DIR=./deploy/nginx/bootstrap docker compose -f compose.prod.yaml up -d nginx
curl -s -o /dev/null -w '%{http_code}\n' http://app.spatialcam.site/.well-known/acme-challenge/x   # 404 = nginx 응답

# 5-2. 먼저 staging 으로 시험(Let's Encrypt 실패 한도 보호) → 통과하면 실제 발급
sudo certbot certonly --dry-run --webroot -w /var/www/certbot --cert-name spatialcam.site \
     -d app.spatialcam.site -d edge.spatialcam.site --agree-tos -m <이메일> --no-eff-email
sudo certbot certonly --webroot -w /var/www/certbot --cert-name spatialcam.site \
     -d app.spatialcam.site -d edge.spatialcam.site --agree-tos -m <이메일> --no-eff-email
sudo ls /etc/letsencrypt/live/spatialcam.site/        # fullchain.pem privkey.pem

# 5-3. 운영 설정으로 교체(.env 의 NGINX_CONF_DIR 기본값 = ./deploy/nginx/prod)
docker compose -f compose.prod.yaml up -d --force-recreate nginx
docker exec spatialcam-prod-nginx-1 nginx -t
```

갱신 후 reload hook — compose 의 `.env` 해석에 기대지 않게 컨테이너 이름으로 직접:
```bash
sudo tee /etc/letsencrypt/renewal-hooks/deploy/reload-nginx.sh > /dev/null <<'EOF'
#!/bin/sh
exec /usr/bin/docker exec spatialcam-prod-nginx-1 nginx -s reload
EOF
sudo chmod 755 /etc/letsencrypt/renewal-hooks/deploy/reload-nginx.sh
sudo /etc/letsencrypt/renewal-hooks/deploy/reload-nginx.sh && echo hook-ok    # --dry-run 은 deploy hook 을 건너뛴다 — 한 번 직접
sudo certbot renew --dry-run          # 갱신 경로 확인(certbot.timer 가 하루 두 번 돈다)
```
reload 는 열린 h2 연결을 닫는다 — 엣지는 14 로 받아 보관·재전송한다(노트북 시험).

확인:
```bash
openssl s_client -connect edge.spatialcam.site:443 -servername edge.spatialcam.site -alpn h2 </dev/null 2>/dev/null \
  | grep -E 'ALPN protocol|Verify return code'                       # h2, 0 (ok)
openssl s_client -connect <EIP>:443 -servername unknown.example </dev/null 2>&1 | grep -i alert   # handshake 거부
curl -s -o /dev/null -w '%{http_code}\n' -H 'Host: evil.example' http://<EIP>/       # 000(444, 응답 없음) — Host 를 반사해 301 하지 않는다
curl -sI https://app.spatialcam.site/ | grep -icE '^strict-transport-security'      # 1 (앱 값은 숨기고 nginx 값 하나)
curl -sI https://app.spatialcam.site/ | grep -iE '^HTTP|content-security-policy'
#   CSP 의 img-src·media-src 에 https://<버킷>.s3.ap-northeast-2.amazonaws.com
```

## 6. 첫 계정·카메라

1. `https://app.spatialcam.site` → `admin` / `ADMIN_PASSWORD` 로그인. (이후 `.env` 의 `ADMIN_PASSWORD` 는 지워도 되지만 compose 가 비면
   시작을 거부하므로 임의 값으로 바꿔 둔다 — 관리자가 이미 있으면 쓰이지 않는다.)
2. 평가 사용자 가입(대시보드).
3. 카메라 출고: 관리자 화면 또는 `POST /api/admin/cameras {"cameraId":"cam-eval64-01"}` → 응답의 `deviceSecret` 은 **한 번만** 나온다.
   사용자가 Jetson 의 `DEVICE_SECRET_FILE`(0600)에 직접 옮긴다 — 채팅·로그·argv 금지.
4. 평가 사용자가 대시보드에서 카메라 claim.

## 7. 링크·업로드 smoke check (배포·재기동마다)

1. 엣지(Jetson, 사용자): `GRPC_SERVER_ADDRESS=edge.spatialcam.site:443 GRPC_TLS=1` + 짧은 영상 `timeout` 실행.
2. **실제 크기 클립 1개가 Jetson 회선(집 상향)에서 deadline(`CLIP_RPC_TIMEOUT_MS`, 기본 10 s) 안에 올라간다** — 엣지 로그에 클립 OK,
   transient 재시도 없음. 회선이 느려 deadline 을 올리면 nginx edge 블록 `grpc_read_timeout`/`grpc_send_timeout`(60 s)도 그 이상인지 같이 본다.
3. 대시보드에 이벤트가 바로 뜨고, **클립·썸네일이 재생된다**. 브라우저 DevTools → Network → `/api/events` 응답의 최근 항목
   `clip.url` 이 **null 이 아니고** `X-Amz-Credential=ASIA…%2Fap-northeast-2%2Fs3%2Faws4_request` 와 `X-Amz-Security-Token` 이 있다
   (ASIA = 역할의 임시 자격 증명. AKIA 면 어딘가에 정적 키가 있다 — 멈추고 확인).
4. `clip.url` 이 null 이면: 서버 로그 `cannot sign object storage links` → 역할 연결·IMDS hop limit 2 확인
   (`aws ec2 describe-instances` 의 `MetadataOptions.HttpPutResponseHopLimit`). 고치면 30 s 안에 링크가 돌아온다.
5. 실제 회선에서: 노트북(Wi-Fi)·휴대폰(LTE)에서 각각 틀린 로그인 → 한쪽의 잠금이 다른 쪽에 번지지 않는다(4절 시험의 실전판).
6. 백업이 돌고 있다: `aws s3 ls s3://<버킷>/backups/ | tail -1` 의 날짜가 오늘(또는 어제 03:15 KST 이후), `tail -3 ~/backups/backup.log` 에 FAILED 없음.

시스템 테스트 전체는 `.local/plans/ec2_deploy_plan.md` §8(포트, 누출 grep, 백업 복원 등).

## 8. 재배포 (서버 코드만)

```bash
free -m                      # available 이 1.5 GB 미만이면 빌드(Gradle) 동안 임베딩을 잠시 내린다:
# docker compose -f compose.prod.yaml stop embedding      (검색만 잠시 안 됨 — 빌드 뒤 start embedding)
# 2절 묶음을 새 SHA 로 rsync 한 뒤
cd ~/spatialcam/spatialcam-server
docker compose -f compose.prod.yaml build server
docker compose -f compose.prod.yaml up -d server     # ≈ 1분 중단 — 엣지는 nginx error_page 덕에 14 로 받아 보관 후 재전송
docker compose -f compose.prod.yaml start embedding  # 내렸다면
```
그 뒤 7절. nginx 설정이 바뀌었으면 `docker exec spatialcam-prod-nginx-1 nginx -t && docker exec spatialcam-prod-nginx-1 nginx -s reload`.

## 9. 평가 모드 (RAG_EVAL_MODE)

평가 서버 = 시연 서버라 `prod` 프로필을 주지 않는다(EvalModeGuard 가 prod 에서 평가 모드를 거부). 평가 기간에만:
`.env` 에 `RAG_EVAL_MODE=true` → `up -d server` → 로그에 eval-mode WARN 1줄. **끝나면 바로** `false` → `up -d server` → WARN 없음,
`referenceTime` 을 보낸 검색이 400, 검색 응답에 `debug` 없음. 평가가 모두 끝나면 `.env` 에 `SPRING_PROFILES_ACTIVE=prod` 를 넣어 다시 켜지지 않게 한다.

## 10. 백업

`deploy/backup.sh` — `pg_dump -Fc` 를 `~/backups`(0700)에 받고, 비어 있지 않을 때만 `s3://<버킷>/backups/` 로 올린 뒤 로컬 사본을 지운다.
실패하면 0 이 아닌 종료 코드와 `backup FAILED at <단계>` 한 줄. 업로드 실패로 남은 로컬 사본은 7일 뒤 지운다. 버킷에는 `backups/` 접두사에만 7일 만료 lifecycle 규칙(U5 에서 클립 접두사와 분리).

```bash
sh ~/spatialcam/spatialcam-server/deploy/backup.sh <버킷>          # 처음 한 번 손으로 → aws s3 ls s3://<버킷>/backups/
crontab -e    # 아래 한 줄(% 가 없는 줄 — crontab 에서 % 는 줄바꿈이다)
# 15 18 * * * sh /home/ubuntu/spatialcam/spatialcam-server/deploy/backup.sh <버킷> >> /home/ubuntu/backups/backup.log 2>&1
```
(18:15 UTC = 03:15 KST.) **복원 연습 1회**(배포 직후):
```bash
docker exec spatialcam-prod-postgres-1 createdb -U spatialcam restore_test
aws s3 cp s3://<버킷>/backups/<파일>.dump - | docker exec -i spatialcam-prod-postgres-1 pg_restore -U spatialcam -d restore_test --no-owner
docker exec spatialcam-prod-postgres-1 psql -U spatialcam -d restore_test -c 'select count(*) from events'   # 운영 DB 와 비교
docker exec spatialcam-prod-postgres-1 dropdb -U spatialcam restore_test
```
트레이드오프: 백업이 클립과 **같은 버킷·같은 역할**이다 — 서버가 털리면 백업도 지울 수 있다. 시연 규모에서는 운영을 단순하게 두고,
따로 떨어진 사본은 **EBS 스냅샷**(배포 직후·평가 전 수동 1회 + DLM 일 1회 7개)으로 둔다.

## 11. 시연 후

`docker compose -f compose.prod.yaml down`(볼륨 유지) → 인스턴스 **중지**(EBS·EIP 요금은 계속 — 계획 §11). 지울 때는 스냅샷을 먼저.
