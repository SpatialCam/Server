# EC2 배포 런북 (spatialcam.site)

사용자가 SSH 로 실행한다. 명령은 그대로 붙여 넣되 **비밀값은 화면·로그·채팅·명령 인자에 내지 않는다**(파일 편집기로 `.env` 에만).
구성 설명은 `compose.prod.yaml` 머리 주석, nginx 세부는 `deploy/nginx/README.md`.

| 항목 | 값 |
|---|---|
| 인스턴스 | Ubuntu 24.04 x86_64, m7i.large, gp3 40 GB 암호화, IMDSv2 필수 + **hop limit 2**, 역할 `spatialcam-server-role`(버킷 하나 Get/Put/Delete/List) |
| 보안 그룹 | 443·80 = 전체, 22 = 내 IP/32. 8080·50051·5432·6333·8000 은 열지 않는다 |
| 이름 | `app.spatialcam.site`(대시보드), `edge.spatialcam.site`(엣지 gRPC) → EIP, Cloudflare **DNS only(회색 구름)** |
| 인증서 | Let's Encrypt 1장, SAN 2개, `--cert-name spatialcam.site` → `/etc/letsencrypt/live/spatialcam.site/` |
| 배치 | `/home/ubuntu/spatialcam/spatialcam-server`(이 레포) + `/home/ubuntu/spatialcam/spatialcam-dashboard/dist` |

**하지 않는 것**
- `docker compose ... down -v` — 볼륨(pgdata·qdrantdata = 계정·이벤트·벡터 전부)이 지워진다. 내릴 때는 `down` 만.
- `.env`·compose 에 `AWS_ACCESS_KEY_ID` 등 `AWS_*` 를 두지 않는다 — SDK 기본 체인이 인스턴스 역할보다 환경 변수를 먼저 집는다.
- `.env` 값에 `$` 를 쓰지 않는다(compose 가 변수로 해석). nginx `error_log` 를 debug 로, 앱 `io.grpc.netty` 를 DEBUG 로 올리지 않는다(기기 비밀번호 헤더가 찍힌다).

---

## 1. 호스트 준비 (처음 한 번)

```bash
# Docker Engine + compose plugin (docker.com 공식 저장소)
sudo apt-get update && sudo apt-get install -y ca-certificates curl
sudo install -m 0755 -d /etc/apt/keyrings
sudo curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/ubuntu $(. /etc/os-release && echo "$VERSION_CODENAME") stable" \
  | sudo tee /etc/apt/sources.list.d/docker.list > /dev/null
sudo apt-get update && sudo apt-get install -y docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin certbot
sudo usermod -aG docker ubuntu        # 다시 로그인해야 적용

# swap 2 GB (메모리 한도 합이 8 GB 에 가깝다 — OOM 완충)
sudo fallocate -l 2G /swapfile && sudo chmod 600 /swapfile && sudo mkswap /swapfile && sudo swapon /swapfile
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab

sudo mkdir -p /var/www/certbot
mkdir -p ~/spatialcam
```

## 2. 소스 묶음 (노트북 → EC2)

EC2 에 GitHub 자격 증명을 두지 않는다. `git archive` 는 submodule(proto)을 빼므로 따로 묶는다. 대시보드는 빌드 산출물(dist)만.

```bash
# 노트북 (grad-project/ 에서). 커밋 해시를 이름에 넣어 어떤 코드인지 남긴다
SHA=$(git -C spatialcam-server rev-parse --short HEAD)
git -C spatialcam-server archive --format=tar --prefix=spatialcam-server/ HEAD > /tmp/sc-$SHA.tar
git -C spatialcam-server/proto archive --format=tar --prefix=spatialcam-server/proto/ HEAD > /tmp/sc-proto-$SHA.tar
tar -cf /tmp/sc-dash-$SHA.tar spatialcam-dashboard/dist          # npm run build 를 마친 dist
scp -i ~/.ssh/<키>.pem /tmp/sc-$SHA.tar /tmp/sc-proto-$SHA.tar /tmp/sc-dash-$SHA.tar ubuntu@<EIP>:~/spatialcam/

# EC2 (SHA = 노트북에서 찍힌 같은 값)
SHA=<해시>
cd ~/spatialcam && for f in sc-$SHA.tar sc-proto-$SHA.tar sc-dash-$SHA.tar; do tar -xf "$f"; done
test -f spatialcam-server/proto/edge_event.proto && test -f spatialcam-dashboard/dist/index.html && echo ok
```

재배포 때 압축을 같은 자리에 풀면 `.env` 는 그대로 남는다(묶음에 없다).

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
docker builder prune -f                              # 빌드 캐시 정리(디스크)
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

## 5. TLS 첫 발급 → 운영 nginx

```bash
cd ~/spatialcam/spatialcam-server
# 5-1. 80 전용 설정으로 nginx (앱으로 가는 경로 없음)
NGINX_CONF_DIR=./deploy/nginx/bootstrap docker compose -f compose.prod.yaml up -d nginx
curl -s -o /dev/null -w '%{http_code}\n' http://app.spatialcam.site/.well-known/acme-challenge/x   # 404 = nginx 응답

# 5-2. 인증서 1장(SAN 2개)
sudo certbot certonly --webroot -w /var/www/certbot --cert-name spatialcam.site \
     -d app.spatialcam.site -d edge.spatialcam.site --agree-tos -m <이메일> --no-eff-email
sudo ls /etc/letsencrypt/live/spatialcam.site/        # fullchain.pem privkey.pem

# 5-3. 운영 설정으로 교체(.env 의 NGINX_CONF_DIR 기본값 = ./deploy/nginx/prod)
docker compose -f compose.prod.yaml up -d --force-recreate nginx
docker compose -f compose.prod.yaml exec -T nginx nginx -t
```

갱신 후 reload hook (root 가 실행 — compose 파일은 절대 경로, TTY 없으니 `-T`):
```bash
sudo tee /etc/letsencrypt/renewal-hooks/deploy/reload-nginx.sh > /dev/null <<'EOF'
#!/bin/sh
exec docker compose -f /home/ubuntu/spatialcam/spatialcam-server/compose.prod.yaml exec -T nginx nginx -s reload
EOF
sudo chmod 755 /etc/letsencrypt/renewal-hooks/deploy/reload-nginx.sh
sudo certbot renew --dry-run          # 갱신 경로 확인(certbot.timer 가 하루 두 번 돈다)
```
reload 는 열린 h2 연결을 닫는다 — 엣지는 14 로 받아 보관·재전송한다(노트북 시험).

확인:
```bash
openssl s_client -connect edge.spatialcam.site:443 -servername edge.spatialcam.site -alpn h2 </dev/null 2>/dev/null \
  | grep -E 'ALPN protocol|Verify return code'                       # h2, 0 (ok)
openssl s_client -connect <EIP>:443 -servername unknown.example </dev/null 2>&1 | grep -i alert   # handshake 거부
curl -sI https://app.spatialcam.site/ | grep -iE '^HTTP|strict-transport|content-security-policy'
#   CSP 의 img-src·media-src 에 https://<버킷>.s3.ap-northeast-2.amazonaws.com
```

## 6. 첫 계정·카메라

1. `https://app.spatialcam.site` → `admin` / `ADMIN_PASSWORD` 로그인. (이후 `.env` 의 `ADMIN_PASSWORD` 는 지워도 되지만 compose 가 비면
   시작을 거부하므로 임의 값으로 바꿔 둔다 — 관리자가 이미 있으면 쓰이지 않는다.)
2. 평가 사용자 가입(대시보드).
3. 카메라 출고: 관리자 화면 또는 `POST /api/admin/cameras {"cameraId":"cam-eval64-01"}` → 응답의 `deviceSecret` 은 **한 번만** 나온다.
   사용자가 Jetson 의 `DEVICE_SECRET_FILE`(0600)에 직접 옮긴다 — 채팅·로그·argv 금지.
4. 평가 사용자가 대시보드에서 카메라 claim.

## 7. 링크 smoke check (배포·재기동마다)

1. 엣지(Jetson, 사용자): `GRPC_SERVER_ADDRESS=edge.spatialcam.site:443 GRPC_TLS=1` + 짧은 영상 `timeout` 실행.
2. 대시보드에 이벤트가 바로 뜨고, **클립·썸네일이 재생된다**. 브라우저 DevTools → Network → `/api/events` 응답의 최근 항목
   `clip.url` 이 **null 이 아니고** `X-Amz-Credential=ASIA…%2Fap-northeast-2%2Fs3%2Faws4_request` 와 `X-Amz-Security-Token` 이 있다
   (ASIA = 역할의 임시 자격 증명. AKIA 면 어딘가에 정적 키가 있다 — 멈추고 확인).
3. `clip.url` 이 null 이면: 서버 로그 `cannot sign object storage links` → 역할 연결·IMDS hop limit 2 확인
   (`aws ec2 describe-instances` 의 `MetadataOptions.HttpPutResponseHopLimit`). 고치면 30 s 안에 링크가 돌아온다.

시스템 테스트 전체는 `.local/plans/ec2_deploy_plan.md` §8(두 회선 로그인 실패 집계, 포트, 누출 grep, 백업 복원 등).

## 8. 재배포 (서버 코드만)

```bash
# 2절 묶음을 새 SHA 로 풀고
cd ~/spatialcam/spatialcam-server
docker compose -f compose.prod.yaml build server
docker compose -f compose.prod.yaml up -d server     # ≈ 1분 중단 — 엣지는 nginx error_page 덕에 14 로 받아 보관 후 재전송
```
그 뒤 7절. nginx 설정만 바뀌었으면 `docker compose -f compose.prod.yaml exec -T nginx nginx -t && docker compose -f compose.prod.yaml exec -T nginx nginx -s reload`.

## 9. 평가 모드 (RAG_EVAL_MODE)

평가 서버 = 시연 서버라 `prod` 프로필을 주지 않는다(EvalModeGuard 가 prod 에서 평가 모드를 거부). 평가 기간에만:
`.env` 에 `RAG_EVAL_MODE=true` → `up -d server` → 로그에 eval-mode WARN 1줄. **끝나면 바로** `false` → `up -d server` → WARN 없음,
`referenceTime` 을 보낸 검색이 400, 검색 응답에 `debug` 없음. 평가가 모두 끝나면 `.env` 에 `SPRING_PROFILES_ACTIVE=prod` 를 넣어 다시 켜지지 않게 한다.

## 10. 백업

```bash
# 매일(cron) — 같은 버킷 backups/ 접두사, 7일 만료 규칙은 그 접두사에만
docker compose -f /home/ubuntu/spatialcam/spatialcam-server/compose.prod.yaml exec -T postgres \
  pg_dump -U spatialcam -Fc spatialcam > /tmp/sc-$(date +%F).dump
```
S3 업로드 방법·복원 연습은 계획 §6(호스트에 AWS CLI 를 두면 인스턴스 역할로 올린다 — 정적 키 없이). 배포 직후·평가 전 EBS 스냅샷 1회.

## 11. 시연 후

`docker compose -f compose.prod.yaml down`(볼륨 유지) → 인스턴스 **중지**(EBS·EIP 요금은 계속 — 계획 §11). 지울 때는 스냅샷을 먼저.
