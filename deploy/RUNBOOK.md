# EC2 배포 런북 (spatialcam.site)

사용자가 실행한다. EC2 에는 SSH 가 없다(키 페어 없음, 보안 그룹 80·443 만, SSM 경유 SSH 도 쓰지 않음) — 관리 접속은 **SSM Session Manager
셸 세션만**, 파일은 S3 경유(2절), `.env` 는 그 세션 안에서 직접 만든다(3절). 이미지는 노트북이
**ECR** 에 올리고 EC2 는 받기만 한다(EC2 에 소스·빌드 도구 없음). 명령은 그대로 붙여 넣되 **비밀값은 화면·로그·채팅·명령 인자에 내지 않는다**
(파일 편집기로 `.env` 에만). 구성 설명은 `compose.prod.yaml` 머리 주석, nginx 세부는 `deploy/nginx/README.md`.
계정 ID·버킷 이름·인스턴스 ID 는 이 문서에 쓰지 않는다 — `<계정>`·`<버킷>`·`<인스턴스>` 자리에 사용자가 넣는다(값은 인프라 인계 문서, 레포 밖).

| 항목 | 값 |
|---|---|
| 인스턴스 | Ubuntu 24.04 x86_64, **m7i-flex.large**(2 vCPU·8 GiB), gp3 40 GiB 암호화, 종료 방지, IMDSv2 필수 + **hop limit 2** |
| 역할 | `spatialcam-ec2-role` — 버킷 하나 Get/Put/Delete/List(**AbortMultipartUpload 없음**), `AmazonSSMManagedInstanceCore`, `AmazonEC2ContainerRegistryReadOnly` |
| 보안 그룹 | 443·80 = 전체. **22 없음**. 8080·50051·5432·6333·8000 은 열지 않는다 |
| 이름 | `app.spatialcam.site`(대시보드), `edge.spatialcam.site`(엣지 gRPC) → EIP, Cloudflare **DNS only(회색 구름)** |
| 인증서 | Let's Encrypt 1장, SAN 2개, `--cert-name spatialcam.site` → `/etc/letsencrypt/live/spatialcam.site/` |
| 이미지 | ECR `spatialcam/server`(태그 = 서버 커밋 SHA, 대시보드 포함), `spatialcam/embedding`(태그 = `embedding/` 트리 해시). 수명 주기: untagged 1일, 최근 5개 |
| 배치 | `/home/ubuntu/spatialcam/app` = 설정 묶음(compose.prod.yaml·deploy/·.env.example·release.env) + `.env`(이 폴더에서만 만든다). 배포 기록 `/home/ubuntu/spatialcam/DEPLOYED` |
| 백업 | DLM 스냅샷 매일 03:00 KST 3장(볼륨 전체) + `deploy/backup.sh` 매일 03:15 KST(pg_dump → S3 `backups/`) — 10절 |
| 컨테이너 이름 | `spatialcam-prod-<서비스>-1` (compose 프로젝트 `spatialcam-prod`) |

**하지 않는 것**
- `docker compose ... down -v` — 볼륨(pgdata·qdrantdata = 계정·이벤트·벡터 전부)이 지워진다. 내릴 때는 `down` 만.
- `.env`·compose 에 `AWS_ACCESS_KEY_ID` 등 `AWS_*` 를 두지 않는다 — SDK 기본 체인이 인스턴스 역할보다 환경 변수를 먼저 집는다.
- `.env` 값에 `$` 를 쓰지 않는다(compose 가 변수로 해석). nginx `error_log` 를 debug 로, 앱 `io.grpc.netty` 를 DEBUG 로 올리지 않는다(기기 비밀번호 헤더가 찍힌다).
- 묶음을 기존 폴더 위에 그냥 `tar -x` 하지 않는다 — 지운·이름 바뀐 nginx conf 가 남아 섞인다(2절의 rsync 로만).
- Session Manager 의 **세션 로그(S3·CloudWatch)를 켜지 않는다** — 켜져 있으면 `.env` 를 편집하는 화면(비밀값)이 로그에 남는다.
- EC2 에서 `docker build`·`git clone` 을 하지 않는다 — 이미지는 ECR 의 태그로만(무엇이 돌고 있는지 = release.env 의 SHA).
- `ufw` 를 켜지 않는다 — Docker 가 iptables 로 ufw 를 우회해 "막힌 줄 알았던 포트" 가 생긴다. 기준은 보안 그룹 + 127.0.0.1 publish.

**첫 배포와 재배포는 길이 다르다**
- **첫 배포**(docker·`~/spatialcam` 이 없는 인스턴스) — [실측-EC2 12-06] 순서: 0 → 1 → 2 → 3(13-1 의 모니터링 키도 이때 같이) →
  13절 머리의 Compose·Engine 확인 → 4 → 13-3 → 5 → 13-2 의 확인 블록 → 6 → 13-4 → 13-5 → 7 → 10.
  모니터링 키가 처음부터 `.env` 에 있으면 4절의 `dc up` 한 번으로 postgres 가 preload·`track_utility=off`·cgroup_parent 를 갖고 뜬다.
  그래서 **13-3 의 postgres 재시작(`dc up -d --no-deps postgres`)과 13-2 의 "첫 적용" 재생성 두 줄은 하지 않는다** — 13-3 은
  `track_utility` 확인 → `monitoring-db.sh` → `\password` 만, 13-2 는 확인 블록만(nginx 도 5절에서 처음 만들어질 때 cgroup_parent 가 들어간다).
  Grafana 키가 아직 없으면 `QDRANT_READ_ONLY_API_KEY` 만 넣고 가도 된다(없으면 어떤 dc 명령도 통과하지 않는다) — 나머지는 13-5 전까지.
- **재배포**: 8절. 모니터링 없이 돌던 스택에 모니터링을 처음 넣는 묶음이면 13절 머리의 순서(13-1 → 13-3 → 13-2 → 13-4 → 13-5)를 따른다.

---

## 0. 사용자 확인 (콘솔, 배포 전)

- [ ] **Budgets**: 크레딧 제외 필터, 알림 ACTUAL 50/80/100 + FORECASTED 100(지출 한도가 없는 계정이라 유일한 비용 안전장치).
- [ ] **Credits** 잔액(Billing → Credits).
- [ ] DLM 첫 스냅샷이 생겼는지(배포 다음 날): `aws ec2 describe-snapshots --owner-ids self --filters Name=tag:aws:dlm:lifecycle-policy-id,Values=<정책>`.
- [ ] 버킷 `backups/` 접두사 7일 만료 수명 주기 규칙(10절).
- [ ] Systems Manager → Session Manager → **Preferences** 에서 S3·CloudWatch 세션 로깅이 꺼져 있다(아래 "하지 않는 것").
- [ ] 시험이 끝나면(늦어도 시연 전) 12절 임시 운영 세션을 **제거**하고 확인 명령까지.

## 1. 준비 (처음 한 번)

### 1-1. 노트북

- AWS CLI v2 + `session-manager-plugin`, `aws configure sso`(IAM Identity Center — 장기 액세스 키 없음, 리전 `ap-northeast-2`).
  권한 세트에 필요한 것: `ecr:GetAuthorizationToken`, `spatialcam/*` 리포의 `ecr:DescribeImages`·`BatchCheckLayerAvailability`·`InitiateLayerUpload`·
  `UploadLayerPart`·`CompleteLayerUpload`·`PutImage`·`BatchGetImage`, 버킷 `deploy/*` 의 `s3:PutObject`, 인스턴스에 대한 `ssm:StartSession`.
- release.sh 는 `docker login` 을 실행마다 만드는 임시 DOCKER_CONFIG 에서 한다 — WSL + Docker Desktop 의 `credsStore: desktop.exe`
  (Windows 자격 증명 관리자)는 ECR 토큰이 커서 `The stub received bad data` 로 실패한다. 평소 `~/.docker/config.json` 은 건드리지 않고,
  토큰은 실행이 끝나면 지워진다(그래서 ECR 을 손으로 다룰 때는 `docker login` 을 따로 해야 한다).
- 셸 환경(계정 값은 여기에만):
  ```bash
  export AWS_PROFILE=<SSO 프로필> ECR_REGISTRY=<계정>.dkr.ecr.ap-northeast-2.amazonaws.com S3_BUCKET=<버킷>
  aws sso login
  aws ssm start-session --target <인스턴스>          # 콘솔 Session Manager 로 열어도 같다
  ```

### 1-2. EC2 호스트 (SSM 세션 안에서)

SSM 세션은 `ssm-user` 로 열린다 — 먼저 `sudo -iu ubuntu` 로 바꾸고(아래 모든 경로·crontab 은 ubuntu 기준), 셸이 바뀐 뒤에 다음 블록을 붙여 넣는다.
셸을 바꾸는 명령은 블록 안에 섞지 않는다(붙여 넣은 줄이 엉뚱한 셸로 간다).
```bash
# Docker Engine + compose plugin (docker.com 공식 apt 저장소), certbot, rsync. AWS CLI 는 snap 으로 이미 설치됨(인계 문서)
sudo apt-get update && sudo apt-get install -y ca-certificates curl rsync
sudo install -m 0755 -d /etc/apt/keyrings
sudo curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc
echo "deb [arch=$(dpkg --print-architecture) signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/ubuntu $(. /etc/os-release && echo "$VERSION_CODENAME") stable" \
  | sudo tee /etc/apt/sources.list.d/docker.list > /dev/null
sudo apt-get update && sudo apt-get install -y docker-ce docker-ce-cli containerd.io docker-buildx-plugin docker-compose-plugin certbot
command -v aws || sudo snap install aws-cli --classic
sudo usermod -aG docker ubuntu
```
그룹 적용: `exit` 로 나간 뒤 `sudo -iu ubuntu` 로 다시 들어와 `docker ps` 가 권한 오류 없이 되는지 본다. 그 다음:
```bash
# swap 2 GB (메모리 한도 합이 8 GB 에 가깝다 — OOM 완충)
sudo fallocate -l 2G /swapfile && sudo chmod 600 /swapfile && sudo mkswap /swapfile && sudo swapon /swapfile
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab

sudo mkdir -p /var/www/certbot
mkdir -p ~/spatialcam/app ~/backups
```

**컨테이너 안에서 역할이 보이는지(hop limit 2 실증)** — 서버 컨테이너가 S3 를 쓰는 길과 같다:
```bash
docker run --rm amazon/aws-cli sts get-caller-identity --query Arn --output text
#   arn:aws:sts::<계정>:assumed-role/spatialcam-ec2-role/i-…   ← 이것이 나와야 한다
#   "Unable to locate credentials" 면 hop limit 1 이다 — 인스턴스 메타데이터 옵션에서 2 로(7절 4번과 같은 원인)
docker image rm amazon/aws-cli
```

## 2. 배포 묶음 (노트북 → ECR·S3 → EC2)

EC2 에 GitHub 자격 증명도, 소스도 두지 않는다. 노트북의 `deploy/release.sh` 가
① 서버 이미지(깨끗한 트리 + 그 커밋의 proto + 깨끗한 대시보드 트리에서 새로 빌드한 dist)와 임베딩 이미지(코드가 바뀐 때만)를 ECR 에,
② EC2 용 설정 묶음(compose.prod.yaml·deploy/·.env.example + 이미지 태그를 적은 release.env)을 버킷 `deploy/` 에 올린다.
설정 묶음을 S3 로 옮기는 이유: SSH·scp 가 없고, EC2 에 레포 읽기 자격 증명을 두지 않기 위해서. 버킷은 역할이 쓸 수도 있으므로
EC2 는 노트북이 출력한 **sha256 이 맞을 때만** 푼다.

```bash
# 노트북 (spatialcam-server 의 깨끗한 트리, 1-1 의 환경 변수)
sh deploy/release.sh
#   … release server=<SHA> dashboard=<SHA> embedding=<트리> proto=<SHA>
#   REL=<서버 SHA>-<대시보드 SHA>     ← 서버 이미지 태그·묶음 이름. 대시보드만 바뀌어도 새 REL(옛 것을 덮어쓰지 않아 되돌릴 수 있다)
#   SUM=<sha256>                      ← 두 줄을 EC2 세션에 그대로 붙여 넣는다
```
임베딩 첫 push 는 약 3.9 GB(압축 전) — 집 상향 회선에 따라 **수십 분 [추정]**, 배포 전날 미리 한 번 해 둔다. 이후 서버만 바뀐 배포는
서버 이미지(≈ 0.5 GB, 대부분 기반 layer 재사용)만 올라간다.

```bash
# EC2 (ubuntu) — 빈 스테이징에 받고, sha256 과 핵심 파일이 맞을 때만 rsync --delete 로 맞춘다(.env 는 묶음에 없으므로 제외해 보존).
# 전부 한 subshell(set -e) — 받기·검증이 실패하면 rsync 까지 가지 않는다
REL=<서버SHA-대시보드SHA>; SUM=<sha256>; BUCKET=<버킷>
( set -e
  cd ~/spatialcam && rm -rf stage stage.tgz && mkdir stage
  aws s3api get-object --region ap-northeast-2 --bucket "$BUCKET" --key "deploy/spatialcam-$REL.tar.gz" stage.tgz > /dev/null
  echo "$SUM  stage.tgz" | sha256sum -c -
  tar -xzf stage.tgz -C stage
  for f in compose.prod.yaml release.env .env.example deploy/backup.sh \
           deploy/nginx/prod/spatialcam.conf deploy/nginx/bootstrap/acme-http.conf; do
    test -s "stage/$f" || { echo "묶음에 $f 없음 — 멈춤" >&2; exit 1; }
  done
  grep -qx "SERVER_TAG=$REL" stage/release.env || { echo "release.env 의 태그가 $REL 이 아니다 — 멈춤" >&2; exit 1; }
  rsync -a --delete --exclude=/.env stage/ ~/spatialcam/app/
  echo "$(date -u +%FT%TZ) $(tr '\n' ' ' < stage/release.env)" >> ~/spatialcam/DEPLOYED
  rm -rf stage stage.tgz
  echo synced
)
```
`deploy/nginx/prod` 디렉터리는 nginx 컨테이너의 bind mount 원본이다 — rsync 는 디렉터리를 두고 파일만 바꾸므로 마운트가 유지된다.
nginx 설정이 바뀌었으면 8절 마지막 줄(nginx -t → reload).

이 아래 모든 compose 명령은 `~/spatialcam/app` 에서 이 함수로(두 env 파일 — `.env` 의 비밀값·레지스트리 + `release.env` 의 태그):
```bash
cd ~/spatialcam/app
dc() { docker compose -f compose.prod.yaml --env-file .env --env-file release.env "$@"; }
dcm() { dc --profile monitoring "$@"; }   # 모니터링(alloy) 포함 — alloy 를 부르거나 스택 전체(down)를 다룰 때(13절)
```
(세션마다 다시 정의한다. 원하면 `~/.bashrc` 에 넣는다.)

## 3. `.env` (처음 한 번)

```bash
cd ~/spatialcam/app
cp .env.example .env && chmod 600 .env
nano .env    # DB_PASSWORD·JWT_SECRET·ADMIN_PASSWORD·QDRANT_API_KEY 는 `openssl rand -base64 48` 출력을 편집기에 붙여 넣는다
             # ECR_REGISTRY=<계정>.dkr.ecr.ap-northeast-2.amazonaws.com, S3_BUCKET=<버킷>, S3_REGION=ap-northeast-2,
             # 빈 S3_* 넷은 지우지 않는다, RAG_EVAL_MODE=false
```

**선택지 — 비밀값을 붙여 넣지 않고 스크립트로 채운다**(값이 화면·셸 기록·명령 인자에 나오지 않는다). `.env.example` 을 한 줄씩 옮기며
아래에 이름을 적은 **빈 `KEY=` 줄에만** 임의 값을 넣는다 — "빈 줄 전부"가 아니다(빈 S3_* 넷·`ANTHROPIC_API_KEY` 는 비어 있어야 한다):
```bash
( set -eu; umask 077; cd ~/spatialcam/app
  test ! -e .env || { echo ".env 가 이미 있다 — 멈춤(덮어쓰지 않는다)" >&2; exit 1; }
  while IFS= read -r line; do
    case "$line" in
      DB_PASSWORD=|QDRANT_API_KEY=)                   printf '%s%s\n' "$line" "$(openssl rand -hex 32)" ;;
      JWT_SECRET=|ADMIN_PASSWORD=)                    printf '%s%s\n' "$line" "$(openssl rand -base64 48)" ;;
      MONITOR_DB_PASSWORD=|QDRANT_READ_ONLY_API_KEY=) printf '%s%s\n' "$line" "$(openssl rand -hex 24)" ;;
      *)                                              printf '%s\n' "$line" ;;
    esac
  done < .env.example > .env
  chmod 600 .env; echo written )
nano .env    # 남은 것만: ECR_REGISTRY, S3_BUCKET, (13-1) GRAFANA_CLOUD_* 셋, (llm 해석기를 쓸 때) SEARCH_INTERPRETER·ANTHROPIC_API_KEY
grep -E '^[A-Z0-9_]+=$' .env                # 아직 빈 키 — 이름만 나온다(값이 있는 줄은 걸리지 않는다)
#   끝났을 때 남아도 되는 것: S3_ENDPOINT S3_ACCESS_KEY S3_SECRET_KEY S3_PUBLIC_ENDPOINT, (rule 해석기면) ANTHROPIC_API_KEY
```
- `DB_PASSWORD`·`QDRANT_API_KEY` 는 hex 여도 된다(12-06 운영 첫 배포가 hex 32 바이트 — 문제 없음 [실측-EC2]). `JWT_SECRET` 은 **base64 여야 한다**
  (서버가 base64 로 풀어 32바이트 이상을 요구한다), `MONITOR_DB_PASSWORD` 는 영숫자만(13-1).
- `.env` 를 확인하는 식에서 키 이름은 `^[A-Z0-9_]+=` 로 잡는다 — 이름에 숫자가 있는 키(`S3_*`)가 있어 `^[A-Z_]+=` 는 그 줄을 놓친다.
  값은 출력하지 않는다(`cut -d= -f1 .env`, 위 grep 처럼 이름만).
- `ADMIN_PASSWORD` 를 이렇게 만들었으면 6절의 출고 때 `.env` 에서 읽어 쓴다(6절 3번) — 사본은 비밀번호 관리자에.

사본은 비밀번호 관리자에만. `JWT_SECRET`·`DB_PASSWORD` 는 한 번 정하면 바꾸지 않는다(토큰 무효·DB 볼륨 비밀번호 불일치).

**`GRPC_DEVICE_AUTH` 는 넣지 않는다**(기본 true = 기기 인증). 끄면 event_id 접두어 검사·본문 camera_id 검사도 함께 꺼진다. 서버는
gRPC 를 loopback 이 아닌 주소에 열 때 인증 끔을 거부하지만(이 compose 는 `GRPC_ADDRESS: 0.0.0.0` 고정이라 기동 실패), **앱을 호스트에서
직접 loopback bind 로 띄우고 nginx 가 `grpc_pass 127.0.0.1:50051` 로 넘기는 구성은 그 검사가 못 잡는다** — 그 구성에서는
`GRPC_DEVICE_AUTH=false` 금지(외부 기기가 인증 없이 아무 camera_id 로 보낼 수 있다).

## 4. 이미지 받기·기동 (nginx 빼고)

```bash
cd ~/spatialcam/app   # dc 함수는 2절
# ECR 로그인 — 역할의 ReadOnly 권한, 토큰 12시간(배포 세션마다 한 번). 자격 증명은 ~/.docker/config.json(0600)에 남는다
aws ecr get-login-password --region ap-northeast-2 | docker login --username AWS --password-stdin "$(grep ^ECR_REGISTRY= .env | cut -d= -f2)"
dcm pull                                 # 첫 pull: 임베딩 ≈ 3.9 GB — 같은 리전 ECR 이라 수 분 [추정]. `dc pull` 은 alloy 이미지를
                                         # 받지 않는다(profiles: monitoring) — 프로필을 켠 dcm 이어야 13절 것까지 한 번에 받는다
dc up -d postgres qdrant embedding server
dc ps                                    # server healthy 까지 ≈ 20 s(노트북 실측 18 s) + 임베딩 모델 적재
```
첫 기동 [실측-EC2 12-06]: 빈 DB 에 Flyway V1–V21 0.316 s, `Started ServerApplication` 10.9 s, WARN/ERROR 0. 모니터링 키가 `.env` 에 있었으므로
postgres 는 처음부터 preload·`track_utility=off`·cgroup_parent 로 떴다(머리말 "첫 배포" — 13-3 의 재시작이 필요 없었다).

확인:
```bash
sudo ss -ltnp | grep -E ':(8080|50051|5432|6333|8000) '        # 8080·50051 만, 둘 다 127.0.0.1
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8080/api/auth/me     # 401 = 살아 있음
dc logs server | grep -E 'object storage|Started|eval|ERROR'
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
cd ~/spatialcam/app
# 5-1. 80 전용 설정으로 nginx (앱으로 가는 경로 없음). 셸 변수가 env 파일보다 우선한다
NGINX_CONF_DIR=./deploy/nginx/bootstrap dc up -d nginx
curl -s -o /dev/null -w '%{http_code}\n' http://app.spatialcam.site/.well-known/acme-challenge/x   # 404 = nginx 응답

# 5-2. 먼저 staging 으로 시험(Let's Encrypt 실패 한도 보호) → 통과했을 때만(&&) 실제 발급.
#      --non-interactive: 붙여 넣은 다음 줄이 certbot 의 질문에 답으로 들어가지 않게(물을 일이 생기면 묻지 않고 실패한다)
sudo certbot certonly --dry-run --non-interactive --webroot -w /var/www/certbot --cert-name spatialcam.site \
     -d app.spatialcam.site -d edge.spatialcam.site --agree-tos -m <이메일> --no-eff-email \
&& sudo certbot certonly --non-interactive --webroot -w /var/www/certbot --cert-name spatialcam.site \
     -d app.spatialcam.site -d edge.spatialcam.site --agree-tos -m <이메일> --no-eff-email
sudo ls /etc/letsencrypt/live/spatialcam.site/        # fullchain.pem privkey.pem

# 5-3. 운영 설정으로 교체(.env 의 NGINX_CONF_DIR 기본값 = ./deploy/nginx/prod)
dc up -d --force-recreate nginx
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
curl -s -D - -o /dev/null https://app.spatialcam.site/ | grep -iE '^HTTP|content-security-policy'
#   CSP 의 img-src·media-src 에 https://<버킷>.s3.ap-northeast-2.amazonaws.com
#   GET 으로 본다 — HEAD(`curl -sI`) 응답에는 CSP 가 없다(VM 실측: 같은 주소에 HEAD 는 200 뿐, GET 에는 있음). HSTS 는 nginx 가 붙여 HEAD 에도 있다
```

## 6. 첫 계정·카메라

1. 관리자 계정 `admin` / `ADMIN_PASSWORD` 는 첫 기동 때 만들어져 있다. **관리자 화면은 없다** — 대시보드는 운영자 계정으로 로그인하면
   "운영자 계정은 대시보드를 사용할 수 없습니다" 화면(AdminBlocked)만 보여 준다. 관리자가 하는 일은 3번의 출고 하나이고 API 로만 한다.
   (이후 `.env` 의 `ADMIN_PASSWORD` 는 지워도 되지만 compose 가 비면 시작을 거부하므로 임의 값으로 바꿔 둔다 — 관리자가 이미 있으면 쓰이지 않는다.)
2. 평가 사용자 가입(대시보드).
3. 카메라 출고: **API 로만** — `POST /api/admin/cameras {"cameraId":"cam-eval64-01"}` → 201 `{cameraId, deviceSecret}`. `deviceSecret` 은
   이 응답에 **한 번만** 나온다(다시 조회·재발급하는 기능이 없다 — 잃으면 다른 id 로 다시 출고). 사용자가 Jetson 의
   `DEVICE_SECRET_FILE`(0600)에 직접 옮긴다 — 채팅·로그·argv 금지. **같은 값이 4번의 claim 에도 필요하다**(대시보드 입력 칸).
   쿠키로 부르는 POST 는 CSRF 토큰이 필요하므로 순서는 login → `GET /api/auth/me`(XSRF-TOKEN 쿠키 발급) → 출고(`X-XSRF-TOKEN` 헤더) → logout:
   ```bash
   # EC2(ubuntu) 또는 노트북. 응답은 화면에 내지 않고 0600 파일로만 받는다. 비밀번호는 argv 가 아니라 stdin(--data @-)으로
   ( set -eu; umask 077; B=https://app.spatialcam.site; CAM=cam-eval64-01
     OUT=~/provision-$CAM.json; test ! -e "$OUT" || { echo "$OUT 가 이미 있다 — 멈춤" >&2; exit 1; }
     D=$(mktemp -d); trap 'rm -rf "$D"' EXIT                    # 쿠키 jar(로그인 토큰이 들어 있다)는 끝나면 폴더째 지운다
     printf 'admin password: ' >&2; stty -echo; IFS= read -r p; stty echo; echo >&2      # 입력은 화면에 보이지 않는다
     printf '{"username":"admin","password":"%s"}' "$p" \
       | curl -sS -o /dev/null -w 'login %{http_code}\n' -c "$D/jar" -H 'Content-Type: application/json' --data @- "$B/api/auth/login"   # 200
     unset p
     curl -sS -o /dev/null -w 'me %{http_code}\n' -b "$D/jar" -c "$D/jar" "$B/api/auth/me"                                             # 200
     X=$(awk '$6 == "XSRF-TOKEN" { print $7 }' "$D/jar"); test -n "$X" || { echo "XSRF-TOKEN 쿠키 없음 — 멈춤" >&2; exit 1; }
     code=$(curl -sS -o "$D/resp" -w '%{http_code}' -b "$D/jar" -H "X-XSRF-TOKEN: $X" -H 'Content-Type: application/json' \
              -d "{\"cameraId\":\"$CAM\"}" "$B/api/admin/cameras")
     if [ "$code" = 201 ]; then mv "$D/resp" "$OUT"; echo "provision 201 → $OUT (0600)"
     else echo "provision $code — 출고되지 않음" >&2; fi          # 409 = 아래 겹침 규칙·이미 있는 id, 403 = X-XSRF-TOKEN 빠짐·관리자 아님
     curl -sS -o /dev/null -w 'logout %{http_code}\n' -X POST -b "$D/jar" -H "X-XSRF-TOKEN: $X" "$B/api/auth/logout"                   # 204
   )
   ```
   - `printf`·`read` 는 셸 내장이라 비밀번호가 프로세스 목록에 남지 않는다. 비밀번호에 `"`·`\` 가 있으면 JSON 이 깨진다(3절처럼 base64·hex 로
     만든 값에는 없다). 3절의 스크립트로 만들어 값을 본 적이 없으면 `read` 줄 대신 `p=$(grep '^ADMIN_PASSWORD=' ~/spatialcam/app/.env | cut -d= -f2-)`(EC2 에서).
   - `X-XSRF-TOKEN` 값은 비밀이 아니다(같은 출처 증명용) — argv 에 있어도 된다. login 응답 본문에는 토큰이 있으므로 `-o /dev/null`.
   - logout 은 쿠키를 지우라는 응답일 뿐 토큰을 폐기하지 않는다(JWT — 만료까지 유효). 그래서 jar 를 지우는 것(trap)이 실제 정리다.
   - `~/provision-<id>.json` 을 `cat` 하지 않는다. `deviceSecret` 값(url-safe base64, 따옴표 안)을 Jetson 의 `DEVICE_SECRET_FILE` 과 4번의
     claim 에 옮긴 뒤 파일을 지운다(`shred -u`). 옮기는 길은 사용자가 정한다(SSH 가 없으므로 EC2 에서 받았으면 화면을 거치게 된다 — 세션 로깅이 꺼져 있어야 한다, 0절).
   - **camera_id 겹침 규칙**: 엣지 event_id 는 `"<camera_id>-…"` 이고 서버는 그 접두어로 기기를 가른다. 그래서 기존 id 와 `-` 경계로
     이어지는 id 는 **양방향으로** 출고되지 않는다 — 기존 `cam-1` 이 있으면 `cam-1-2`(아래), 기존 `cam-1-2` 가 있으면 `cam-1`(위)이
     **409**("cameraId must not extend, or be extended by, an existing camera id at a '-' boundary …", 상대 id 는 응답에 없음).
     `cam-10`·`cam-1_2`·`cam-1.2` 처럼 경계에 `-` 가 없는 비슷한 id, 대소문자만 다른 id 는 출고된다. 409 면 다른 id 를 고른다.
   - **배포 전 점검**(이 규칙 이전에 출고된 행): 결과가 비어 있어야 한다.
     ```bash
     dc exec -T postgres psql -U spatialcam -d spatialcam -c \
       "select a.camera_id, b.camera_id from cameras a join cameras b on starts_with(b.camera_id, a.camera_id || '-');"
     ```
     서버도 기동 때마다 같은 검사를 하고 쌍마다 WARN `camera ids overlap at a '-' boundary: '<짧은 id>' is a prefix of '<긴 id>'` 를 남긴다.
   - **결과·WARN 이 있으면**(사람이 결정): 짧은 쪽 기기는 긴 쪽 기기의 event_id 를 통과시킬 수 있다(남의 데이터를 읽거나 덮어쓰지는
     못하지만, id 를 맞혀 선점하면 긴 쪽 기기의 이벤트·클립이 거부된다). 둘 중 한 기기를 **새 id 로 다시 출고** — 겹치지 않는 새 id 로
     출고 → 새 `deviceSecret` 을 사용자가 그 Jetson 의 `DEVICE_SECRET_FILE` 에 옮기고 엣지 `CAMERA_ID` 를 새 id 로 바꿔 재시작 → 주인이
     대시보드에서 새 카메라를 claim. 옛 id 의 이벤트·프로필은 옛 카메라에 남는다(옮기는 기능 없음) — 어느 쪽을 바꿀지는 그 영향을 보고 정한다.
4. 평가 사용자가 대시보드에서 카메라 claim — 카메라 id 와 3번의 `deviceSecret` 을 넣는다(`POST /api/cameras {cameraId, deviceSecret}`).

## 7. 링크·업로드 smoke check (배포·재기동마다)

1. 엣지(Jetson, 사용자): `GRPC_SERVER_ADDRESS=edge.spatialcam.site:443 GRPC_TLS=1` + 짧은 영상 `timeout` 실행.
2. **실제 크기 클립 1개가 Jetson 회선(집 상향)에서 deadline(`CLIP_RPC_TIMEOUT_MS`, 기본 10 s) 안에 올라간다** — 엣지 로그에 클립 OK,
   transient 재시도 없음. 회선이 느려 deadline 을 올리면 nginx edge 블록 `grpc_read_timeout`/`grpc_send_timeout`(60 s)도 그 이상인지 같이 본다.
3. 대시보드에 이벤트가 바로 뜨고, **클립·썸네일이 재생된다**. 브라우저 DevTools → Network → `/api/events` 응답의 최근 항목
   `clip.url` 이 **null 이 아니고** `X-Amz-Credential=ASIA…%2Fap-northeast-2%2Fs3%2Faws4_request` 와 `X-Amz-Security-Token` 이 있다
   (ASIA = 역할의 임시 자격 증명. AKIA 면 어딘가에 정적 키가 있다 — 멈추고 확인).
4. `clip.url` 이 null 이면: 서버 로그 `cannot sign object storage links` → 역할 연결·IMDS hop limit 2 확인
   (노트북에서 `aws ec2 describe-instances` 의 `MetadataOptions.HttpPutResponseHopLimit`). 고치면 30 s 안에 링크가 돌아온다.
5. 실제 회선에서: 노트북(Wi-Fi)·휴대폰(LTE)에서 각각 틀린 로그인 → 한쪽의 잠금이 다른 쪽에 번지지 않는다(4절 시험의 실전판).
6. 백업이 돌고 있다: `aws s3 ls --region ap-northeast-2 s3://<버킷>/backups/ | tail -1` 의 날짜가 오늘(또는 어제 03:15 KST 이후), `tail -3 ~/backups/backup.log` 에 FAILED 없음.

서버 쪽 대조(엣지가 보냈다는 수와 맞추기) — 방금 올라온 것만 센다:
```bash
CAM=<camera_id>
dc exec -T postgres psql -U spatialcam -d spatialcam -Atc "
  select 'events',   count(*) from events             where camera_id = '$CAM' and received_at > now() - interval '30 minutes'
  union all select 'clips',    count(*) from clips              where camera_id = '$CAM' and received_at > now() - interval '30 minutes'
  union all select 'segments', count(*) from recording_segments where camera_id = '$CAM' and received_at > now() - interval '30 minutes';"
```
- `events.raw` 는 **bytea**(eventDTO 원본 직렬화)라 `raw->>'…'` 를 쓸 수 없다(`operator does not exist: bytea ->> unknown`). 필드로 가를 때는
  컬럼(`type`·`camera_id`·`wall_time`·`received_at`)이나 jsonb 인 `payload` 를 쓴다 — 예: `select type, count(*) from events where … group by type`.
- nginx 로그의 `[warn] … delaying request, excess: …, by zone "edge_req"` 는 **정상**이다 — edge 블록의 `limit_req burst=40`(nodelay 없음)이
  몰린 요청을 늦춰서 통과시킨 것이고 거부가 아니다(12-06 운영 첫 업로드에서 3건 [실측-EC2]). 거부는 `[error] … limiting requests` 이고
  엣지에는 8 RESOURCE_EXHAUSTED 로 간다 — 이쪽이 보이면 확인한다.

시스템 테스트 전체는 `.local/plans/ec2_deploy_plan.md` §8(포트, 누출 grep, 백업 복원 등).

## 8. 재배포

```bash
# 노트북: sh deploy/release.sh → REL·SUM 두 줄
# EC2: 2절의 받기 subshell(새 REL·SUM) → 아래
cd ~/spatialcam/app
aws ecr get-login-password --region ap-northeast-2 | docker login --username AWS --password-stdin "$(grep ^ECR_REGISTRY= .env | cut -d= -f2)"
dc pull server embedding                 # 임베딩 태그가 그대로면 받을 것이 없다
dc up -d server embedding                # 서버 ≈ 1분 중단 — 엣지는 nginx error_page 덕에 14 로 받아 보관 후 재전송
```
주의: `--no-deps` 가 아니라서 compose 의 postgres·qdrant 설정(command·망·환경)이 바뀐 묶음이면 그 둘도 재생성된다(postgres 는 수 초 중단).
바뀐 줄 모르는 재생성을 피하려면 `dc up -d --no-deps server embedding`. 모니터링을 처음 넣는 묶음은 13절 순서를 따른다.
옛 이미지 정리(디스크 40 GiB — `docker image prune` 은 태그가 붙은 옛 이미지를 지우지 않는다). 리포마다 최근 3개만 남긴다 —
돌고 있는 컨테이너의 이미지는 docker 가 거부하므로 지워지지 않는다:
```bash
REG=$(grep ^ECR_REGISTRY= .env | cut -d= -f2)
for repo in spatialcam/server spatialcam/embedding; do
  docker image ls "$REG/$repo" --format '{{.CreatedAt}}|{{.Repository}}:{{.Tag}}' | sort -r | tail -n +4 | cut -d'|' -f2 \
    | xargs -r docker image rm
done
docker image prune -f
```
그 뒤 7절. nginx 설정이 바뀌었으면 `docker exec spatialcam-prod-nginx-1 nginx -t && docker exec spatialcam-prod-nginx-1 nginx -s reload`.

**배포 전 Flyway 대조를 스크립트로 할 때**(적용된 버전·checksum 을 기준표와 비교): **행 수가 0 이면 실패**로 판정하게 쓴다. 질의가 실패하거나
컨테이너 이름이 틀려 입력이 비면, "다른 줄이 없다"만 보는 비교는 OK 를 낸다(빈 입력이 OK 로 판정된 일이 있었다).
```bash
dc exec -T postgres psql -U spatialcam -d spatialcam -Atc \
  "select version, checksum from flyway_schema_history where success order by installed_rank" > /tmp/flyway.now
N=$(wc -l < /tmp/flyway.now); [ "$N" -gt 0 ] || echo "Flyway 행 0 — 대조하지 않고 멈춤" >&2
[ "$N" -gt 0 ] && diff <기준표 파일> /tmp/flyway.now && echo "flyway OK ($N rows)"      # 기준표 줄 수와 N 도 같아야 한다(diff 가 본다)
```
**되돌리기**: 이전 REL·SUM 으로 2절 받기(묶음은 버킷 `deploy/` 에 남아 있다) → ECR 재로그인(4절 첫 줄) → `dc pull server embedding && dc up -d server embedding`.
ECR 은 최근 5개 이미지만 남는다 —
그보다 오래된 SHA 는 노트북에서 다시 release. Flyway 는 되돌리지 않으므로 마이그레이션이 든 배포는 앞으로만 고친다.

## 9. 평가 모드 (RAG_EVAL_MODE)

평가 서버 = 시연 서버라 `prod` 프로필을 주지 않는다(EvalModeGuard 가 prod 에서 평가 모드를 거부). 평가 기간에만:
`.env` 에 `RAG_EVAL_MODE=true` → `dc up -d server` → 로그에 eval-mode WARN 1줄. **끝나면 바로** `false` → `dc up -d server` → WARN 없음,
`referenceTime` 을 보낸 검색이 400, 검색 응답에 `debug` 없음. 평가가 모두 끝나면 `.env` 에 `SPRING_PROFILES_ACTIVE=prod` 를 넣어 다시 켜지지 않게 한다.

## 10. 백업

두 가지를 같이 둔다 — 하는 일이 다르다:

| | DLM 스냅샷 (콘솔에서 설정됨) | `deploy/backup.sh` (pg_dump) |
|---|---|---|
| 무엇 | 루트 볼륨 전체(Postgres·Qdrant 볼륨, 설정, 인증서) | Postgres 논리 덤프(`-Fc`) |
| 언제·보관 | 매일 03:00 KST, 3장 | 매일 03:15 KST, 버킷 `backups/` 7일(수명 주기 규칙 — 사용자 콘솔) |
| 복구 | 인스턴스 통째(새 볼륨 → 새 인스턴스) — crash-consistent, WAL 로 복구 | 테이블·행 단위, 다른 DB 로 복원해 비교 가능 |
| 약점 | 일부만 되살리기 어렵다. 같은 계정 | 같은 버킷·같은 역할(서버가 털리면 지울 수 있다). 벡터(Qdrant)는 없음 — 재인덱싱으로 다시 만든다 |

`backup.sh` 는 덤프를 `~/backups`(0700)에 받고, 비어 있지 않을 때만 **단일 PUT**(`s3api put-object`)으로 올린 뒤 로컬 사본을 지운다
(`aws s3 cp` 는 8 MB 를 넘으면 multipart 로 바꾸고, 실패 때 부르는 AbortMultipartUpload 는 역할에 없다). 실패하면 0 이 아닌 종료 코드와
`backup FAILED at <단계>` 한 줄. 업로드 실패로 남은 로컬 사본은 7일 뒤 지운다.

```bash
sh ~/spatialcam/app/deploy/backup.sh <버킷>          # 처음 한 번 손으로 → aws s3 ls --region ap-northeast-2 s3://<버킷>/backups/
crontab -e    # (ubuntu) 아래 한 줄 — % 가 없는 줄(crontab 에서 % 는 줄바꿈이다)
# 15 18 * * * sh /home/ubuntu/spatialcam/app/deploy/backup.sh <버킷> >> /home/ubuntu/backups/backup.log 2>&1
```
(18:15 UTC = 03:15 KST — 스냅샷 15분 뒤.) **복원 연습 1회**(배포 직후):
```bash
docker exec spatialcam-prod-postgres-1 createdb -U spatialcam restore_test
aws s3 cp --region ap-northeast-2 s3://<버킷>/backups/<파일>.dump - | docker exec -i spatialcam-prod-postgres-1 pg_restore -U spatialcam -d restore_test --no-owner
docker exec spatialcam-prod-postgres-1 psql -U spatialcam -d restore_test -c 'select count(*) from events'   # 운영 DB 와 비교
docker exec spatialcam-prod-postgres-1 dropdb -U spatialcam restore_test
```
얼굴 데이터 파기와의 관계: 프로필을 지워도 스냅샷에는 최대 3일, 덤프에는 최대 7일 남는다(버킷 버전 관리는 꺼 두었다) — 고지 문구에 보관 기간을 적는다.

## 11. 시연 후

`dcm down`(볼륨 유지 — 프로필 없는 `dc down` 은 alloy 를 남기고 mon-net 을 못 지운다, VM 실측) → 인스턴스 **중지**(EBS·EIP 요금은 계속 — 계획 §11).
완전히 정리할 때(사용자): 종료 방지 해제 → 인스턴스 종료 → **EIP 릴리스** → DLM 정책 비활성화 → 스냅샷·ECR 이미지·버킷 정리 → 도메인 자동 갱신 판단.
모니터링(13절): Grafana Cloud 토큰 **폐기**(Access Policy 에서 삭제 — 인스턴스를 중지만 해도 토큰은 살아 있다. verify1204 도 같은 서버용 토큰을 쓰므로 그쪽 alloy 도 내린 뒤에), 필요하면 스택 삭제.

## 12. 임시 운영 세션 — Claude Code (배포 확인·k6 기간에만)

운영 서버에 에이전트를 상시 두지 않는다. 배포 확인과 EC2 k6 측정 기간에만 설치하고, 끝나면(늦어도 시연 전) 지운다.

**어느 사용자로**: 별도 리눅스 사용자 `claude-ops` 를 만들고 `docker` 그룹에만 넣는다(sudo 없음). 이유:
- 지울 때 `userdel -r` 한 번으로 설치본·로그인 토큰·설정이 홈째 사라진다(`ubuntu` 홈에 흔적이 섞이지 않는다).
- `~/spatialcam/app/.env`(0600, ubuntu 소유)와 `ubuntu` 의 ECR 로그인(`~/.docker/config.json`)을 그냥은 읽지 못한다 — 실수로 비밀값을 출력할 길이 하나 준다.
  그래서 `.env` 가 필요한 compose 명령(`dc pull`·`dc up`)은 사용자가 `ubuntu` 세션에서 한다. 에이전트는 상태 확인·로그·k6 만.
- **한계를 명시한다**: `docker` 그룹은 사실상 root 와 같다(`docker run -v /:/host …` 로 호스트 전체를 읽고 쓸 수 있다). 컨테이너 환경 변수도
  `docker inspect` 로 보인다(JWT_SECRET·DB_PASSWORD 포함). 또 호스트의 모든 프로세스는 IMDS 로 **인스턴스 역할**(버킷 쓰기·삭제, ECR 읽기, SSM)을
  받을 수 있다. 사용자 분리는 실수 방지이지 격리가 아니다 — 그래서 아래 규칙과 **기간 제한**이 방어선이다.

**설치·로그인 (사용자, SSM 세션에서)**:
```bash
sudo useradd -m -s /bin/bash -G docker claude-ops
```
`sudo -iu claude-ops` 로 바꾼 뒤:
```bash
curl -fsSL https://claude.ai/install.sh | bash     # 네이티브 설치(Node 불필요, ~/.local 아래). Node LTS + npm 방식을 쓰려면 아래 주석
#   (대안) NodeSource 등으로 Node LTS 설치 → sudo npm i -g @anthropic-ai/claude-code   — 이 경우 제거 때 npm uninstall·Node 제거도
claude                                            # 로그인(화면의 URL 을 노트북 브라우저에서 열어 코드 붙여 넣기) → Remote Control 켜기
```
Remote Control 은 **claude.ai 계정이 이 서버로 들어오는 길**이다(IAM·SSM 밖) — 그 계정에 MFA 가 켜져 있을 때만 쓴다.

k6 스크립트와 평가 계정 자격 증명 — 사용자가 `ubuntu` 세션에서 넣는다(claude-ops 는 sudo 가 없고 ubuntu 홈을 읽지 못한다):
```bash
sudo install -d -o claude-ops -g claude-ops -m 700 /home/claude-ops/load
sudo install -o claude-ops -g claude-ops -m 644 ~/spatialcam/app/eval/load/search_30vu.js /home/claude-ops/load/
# 평가 사용자(관리자 아님) 이름 Enter, 비밀번호 Enter(비밀번호는 화면에 안 보인다) — 셸 기록·argv 에 남지 않는다
sudo -u claude-ops sh -c 'umask 077; read -r u; stty -echo; read -r p; stty echo; echo; printf "EVAL_USERNAME=%s\nEVAL_PASSWORD=%s\n" "$u" "$p" > /home/claude-ops/load/eval.env'
```
(값은 셸 내장 `read`·`printf` 로만 다룬다. 평가 계정의 비밀번호는 에이전트가 읽을 수 있다는 전제다 — 관리자 계정을 쓰지 않고,
시험이 끝나면 대시보드에서 그 비밀번호를 바꾼다.) 에이전트는 eval/load/README 의 EC2 명령(`docker run --env-file ~/load/eval.env …`)으로 돌린다 — 파일을 셸로 source 하거나
cat 하지 않는다(docker 가 줄을 그대로 읽으므로 공백·특수문자가 있는 비밀번호도 된다). 배포마다 스크립트가 바뀌었으면 첫 `install` 줄만 다시.
시작 전 메모리: `free -m` 의 available 이 **1 GB 이상**일 때만(compose mem_limit 합 ≈ 7.6 GB / 8 GiB — alloy 384m 포함, swap 2 GB). 모자라면 시작하지 않는다.

**규칙 (Jetson 과 같음 — 세션 첫 메시지로 그대로 준다)**:
- 할 수 있는 것: `docker ps`·`docker logs`·`docker stats`, `curl` 로 상태 확인, `docker pull`(공개 이미지·k6), k6 실행(`eval/load/README.md` 의 EC2 절).
- 하지 않는 것: 코드·설정 파일 수정, git commit·push, `dc up`/`down`/`pull`(사용자가 ubuntu 에서), `docker inspect`·`docker exec … env`·`compose config`
  (비밀값이 보인다), `.env`·비밀값·토큰 출력, `aws s3 rm`·`aws` 쓰기 명령, `sudo`, 이 문서의 "하지 않는 것" 전부.
- k6 측정 중에는 세션이 아무것도 하지 않고 기다린다(측정값에 섞이지 않게). 결과는 요약 6줄 + docker stats 만 보고.

**제거 (사용자, 시험 끝 — 늦어도 시연 전)**:
```bash
sudo pkill -u claude-ops; sleep 2; sudo pkill -9 -u claude-ops; sleep 1     # 남은 프로세스(돌던 세션 포함)를 끝낸다
sudo userdel -r claude-ops || { sleep 3; sudo pkill -9 -u claude-ops; sudo userdel -r claude-ops; }   # 홈(설치본·토큰·eval.env) 통째로
sudo find /tmp /var/tmp -mindepth 1 -maxdepth 1 -uid "$(getent passwd claude-ops | cut -d: -f3)" -exec rm -rf {} + 2>/dev/null || true   # (uid 가 이미 없으면 건너뜀)
docker image rm grafana/k6 2>/dev/null || true
# npm 방식으로 설치했다면 추가로: sudo npm uninstall -g @anthropic-ai/claude-code, Node 를 지울지 결정(서버는 Node 를 쓰지 않는다)
id claude-ops; ls -d /home/claude-ops; getent group docker      # "no such user", 없음, docker 그룹에 claude-ops 없음
command -v claude || echo "claude not on PATH"
```
로그인 토큰은 홈과 함께 파일째 지워졌다. 무효화는 claude.ai 계정 설정에서 이 기기의 로그인·Remote Control 세션을 지워서 한다.
평가 계정 비밀번호도 이때 바꾼다.

## 13. 모니터링 (Grafana Cloud — 수치만)

구성·누가 무엇에 닿는가는 `compose.prod.yaml` 머리말과 `deploy/alloy/config.alloy`. 새로 여는 인바운드 포트는 없다(8081·12345 publish 안 함).
서버 이미지는 b08e38b 이후 커밋이어야 한다(management 포트 8081). **8절의 받기·ECR 로그인·`dc pull server embedding` 까지 한 뒤** 시작한다.
순서(첫 적용): 13-1 → 13-3 → 13-2 → 13-4 → 13-5 (postgres 를 먼저 — 13-2 의 `dc up` 이 postgres 를 몰래 재생성하지 않게). 하나라도
어긋나면 멈추고 13-6.

규칙:
- alloy 를 부르는 명령은 모두 `dcm`(= `dc --profile monitoring`, 4절)으로, `up`·`create` 에는 늘 `--no-deps`. alloy 는 server·postgres·
  qdrant 에 depends_on 이 있어서, --no-deps 없이 `create alloy` 하면 설정이 바뀐 의존 컨테이너(.env 가 바뀐 server 등)를 **재생성하고
  멈춘 채로 둔다**(VM 일회용 실측: postgres·server 가 Recreated → created). 프로필 없는 `dc stop|logs|restart alloy` 는 동작하지만
  (서비스를 이름으로 지정하면 프로필이 켜진다) `dc down` 은 alloy 를 남긴다.
- 서버만 되돌린(nomon) 상태에서는 server 를 건드리는 **모든** dc 명령에 `-f deploy/compose.nomon.yaml` 을 붙인다 — 빠뜨리면 mon-net
  으로 돌아가 다시 실패한다.
- 서브넷 192.168.230.0/28(mon-net)·192.168.231.0/28(mon-egress)을 바꾸면 compose 의 server·alloy 고정 주소, config.alloy 의 server
  주소, imds-block.service, 이 절의 grep 값을 같이 바꾼다.

Compose·Engine 확인(비재귀 bind `bind.recursive: disabled` 와 `!override` 를 쓴다 — VM 에서 Compose v5.1.4·Engine 29.5.3, EC2 에서
Compose v5.8.1·Engine 29.10.1(cgroup driver systemd·v2, iptables nf_tables)로 확인 [실측-EC2 12-06], 최소 버전은 확인하지 않았다):
```bash
docker compose version; docker version --format '{{.Server.Version}}'
docker info --format '{{.CgroupDriver}}'      # systemd — 아니면(cgroupfs) 멈춘다: 컨테이너는 뜨지만 cgroup_parent 경로가 달라
                                              # alloy 의 keep 규칙에 안 맞아 컨테이너 지표가 조용히 사라진다(cgroupfs 는 미검증)
dc config -q && dc -f deploy/compose.nomon.yaml config -q && echo CONFIG-OK
dc config --services | grep -c '^alloy$'      # 0 — 프로필 없이 alloy 가 끼지 않는다
NG=nginx:1.30.8@sha256:755983e0e0e568e4c86297cc91485d7a6f9fb73e42d8a19cdba3eac9e8b8cfc9   # curl 이 들어 있는 이미 받은 이미지
```

**13-1. 처음 한 번 (사용자)**
1. Grafana Cloud 무료 스택(아시아 태평양 지역). Prometheus 카드의 remote_write URL·숫자 Username, Access Policy(범위 **metrics:write 만**, 만료일 지정) 토큰.
2. `.env` 에 다섯 키(값은 화면에 내지 않는다): `GRAFANA_CLOUD_PROM_URL`·`GRAFANA_CLOUD_PROM_USER`·`GRAFANA_CLOUD_TOKEN`,
   `MONITOR_DB_PASSWORD`(영숫자만 — `openssl rand -hex 24`), `QDRANT_READ_ONLY_API_KEY`(`openssl rand -hex 24`, QDRANT_API_KEY 와 다른 값).
   `MANAGEMENT_PORT`·`MANAGEMENT_ADDRESS` 는 넣지 않는다(compose 가 고정 — 비면 서버가 기동을 거부한다).
   `SPATIALCAM_ENV` 도 두지 않는다 — 비면 모든 시리즈가 env="prod"(config.alloy external_labels). 같은 스택으로 보내는 시험 서버
   (verify1204)는 자기 compose override 에서 SPATIALCAM_ENV=verify1204 를 준다. 대시보드는 변수 env 로 고른다.
   평가 뒤 분리 후보: alloy 만 읽는 `.env.monitoring`(0600) — 지금은 server 도 env_file 로 Grafana 토큰·모니터 비밀번호를 받는다.
```bash
cut -d= -f1 .env | grep -E '^(GRAFANA_CLOUD_PROM_URL|GRAFANA_CLOUD_PROM_USER|GRAFANA_CLOUD_TOKEN|MONITOR_DB_PASSWORD|QDRANT_READ_ONLY_API_KEY)$' | wc -l   # 5
grep -cE '^MANAGEMENT_' .env                                                                                                          # 0
```
**토큰 교체**(만료·유출): Grafana 에서 새 토큰 → `.env` 의 `GRAFANA_CLOUD_TOKEN` 만 바꿈 → `dcm up -d --no-deps alloy`(alloy 만 재생성 —
server 도 env_file 로 같은 .env 를 읽지만 --no-deps 라 건드리지 않는다. 다음 server 재배포 때 함께 반영) → 옛 토큰 폐기.

**13-2. 노출 확인**
(첫 배포에서는 아래 재생성 두 줄을 하지 않는다 — 머리말. 5절 뒤에 "매 재배포" 확인 블록만.)
모니터링 첫 적용(13-3 다음 — postgres 는 이미 재생성됨):
```bash
dc up -d --no-deps qdrant embedding server   # qdrant 는 읽기 전용 키를 새로 읽는다(재생성). 서버 ≈ 1분 중단
dc up -d --no-deps nginx                     # cgroup_parent·conf(/actuator 404) — 443/80 수 초 중단. reload 로는 cgroup 이 안 바뀐다
```
이 묶음(모니터링 첫 적용)은 cgroup_parent 로 config hash 가 바뀌어 **모든 서비스가 한 번 재생성**된다: postgres(13-3, 수 초),
qdrant(수 초), embedding(모델 재적재 동안 검색 불가 — verify 33 s), server(8–49 s — 열린 SSE 가 있으면 graceful 대기),
nginx(수 초), alloy(13-5 에서 처음 만든다). 하나라도 빠지면 13-5 의 CgroupParent 확인이 6 이 되지 않는다.
매 재배포(8절의 `dc up -d server embedding` 뒤)마다 아래 확인:
```bash
# 실패 두 가지 — 둘 다 13-6 의 "서버만 되돌리기"로 서비스를 먼저 살린다:
#  (a) `dc up` 자체가 "Address already in use" 로 실패: 고정 주소(.2·.3)를 다른 컨테이너가 가졌다. compose 의 ip_range(동적은
#      .8–.14)가 막지만, ip_range 없이 만든 옛 망이 남아 있으면 생긴다(compose 는 이미 있는 망의 IPAM 을 고치지 않는다):
#      docker network inspect spatialcam-prod_mon-net --format '{{json .IPAM.Config}}'   # "IPRange":"192.168.230.8/29","Gateway":"192.168.230.1" 이어야
#      복구(IPRange 가 없을 때 — 망만 다시 만든다, 볼륨 아님. postgres 재생성 수 초·수집 몇 분 끊김. VM 일회용으로 재현·복구 확인):
#        docker stop spatialcam-prod-alloy-1
#        for c in server postgres qdrant alloy; do docker network disconnect -f spatialcam-prod_mon-net spatialcam-prod-$c-1 2>/dev/null; done
#        docker network rm spatialcam-prod_mon-net
#        dc up -d --no-deps --force-recreate postgres qdrant server && dcm up -d --no-deps --force-recreate alloy
#  (b) 컨테이너는 떴는데 앱이 8081 bind 실패: 로그에 BindException·"Address not available"
dc logs --since 3m server | grep -E 'Started ServerApplication|BindException|Address not available' | tail -3
for c in server postgres qdrant alloy; do docker inspect spatialcam-prod-$c-1 --format "$c {{with index .NetworkSettings.Networks \"spatialcam-prod_mon-net\"}}{{.IPAddress}}{{end}}" 2>/dev/null; done
# server 192.168.230.2 · alloy 192.168.230.3 (만들기 전이면 빠짐) · postgres·qdrant 는 192.168.230.8–14 안이면 된다 — 동적 배정이라
# docker 재시작·재생성 때 둘이 서로 바뀔 수 있다(VM 실측 .8↔.9). 고정 주소 .2·.3 과 겹치지만 않으면 정상
ss -ltnp | grep -c ':8081 '     # 0 — 호스트에 8081 이 없다
curl -s -o /dev/null -w '%{http_code}\n' https://app.spatialcam.site/actuator/health       # 404 (nginx)
curl -s -o /dev/null -w '%{http_code}\n' https://app.spatialcam.site/actuator/prometheus   # 404
docker run --rm --network spatialcam-prod_mon-net --entrypoint curl $NG -s http://192.168.230.2:8081/actuator/health  # {"status":"UP"}
docker run --rm --network spatialcam-prod_app-net --entrypoint curl $NG -s -m 3 http://server:8081/actuator/health || echo "unreachable (ok)"
```

**13-3. Postgres — pg_stat_statements·모니터 계정**
compose 의 postgres `command`(shared_preload_libraries)를 읽게 재시작한다 — 수 초 동안 서버 요청이 실패하고 Hikari 가 다시 붙는다.
**첫 배포**(4절에서 postgres 를 이 compose 로 처음 만든 경우)에는 아래 첫 두 줄(재시작·Hikari 확인)을 건너뛰고 `show …track_utility` 부터 한다.
```bash
dc up -d --no-deps postgres
dc logs --since 2m server | grep -iE 'error|hikari' | tail -5     # 30 s 안에 조용해지는지
docker exec spatialcam-prod-postgres-1 psql -U spatialcam -d spatialcam -Atc 'show pg_stat_statements.track_utility'   # off — 아래 \password 가 통계에 남지 않게(먼저 확인)
# monitoring-db.sh 는 off 가 아니거나, pg_stat_statements 에 password 문장이 이미 남아 있으면(재시작·재생성 뒤에도 남는다 — save=on)
# 멈춘다. 남아 있으면: SELECT pg_stat_statements_reset(); 뒤 다시 실행하고 \password 로 **새** 비밀번호(옛 값은 읽혔을 수 있다)
sh deploy/monitoring-db.sh                 # pg_stat_statements ok · monitor role: login=true pg_monitor=true
docker exec -it spatialcam-prod-postgres-1 psql -U spatialcam -d spatialcam -c '\password spatialcam_monitor'   # .env 의 MONITOR_DB_PASSWORD 와 같은 값
```
주의: pg_monitor 는 `pg_stat_activity.query`(다른 세션이 지금 돌리는 SQL 문장 — 바인드 값이 아니라 문장)도 읽는다. alloy 설정은 그 문장을
보내지 않지만(stat_statements 원문은 alloy 안에서 op·table 라벨로 줄이고 버린다, pg_stat_activity_* 는 상태별 개수뿐) 모니터 비밀번호를
가진 쪽은 읽을 수 있다.
쿼리 패널의 table 라벨은 config.alloy `pg_query` 의 허용 목록(V21 의 public 테이블)에 있는 이름만 나온다 — **Flyway 로 테이블을 더하면
그 목록에도 더한다**(안 하면 other). 갱신 직후 5분은 같은 queryid 에 op·table 라벨이 둘일 수 있다 — 대시보드 식(`topk by (queryid) (1, …)`)은 이를 견딘다
(직접 조인하는 쿼리를 쓸 때는 `max by` 가 아니라 이 형태로). 원문 대조: `SELECT query FROM pg_stat_statements WHERE queryid = <값>`(EC2 에서).

**13-4. IMDS 차단 (alloy 의 두 망 → 169.254.169.254)**
규칙은 raw 표 PREROUTING 에 있고, 정상 부팅에서는 docker 보다 먼저 시작한다. docker 는 raw 표의 PREROUTING 을 비우지 않으므로
docker 를 다시 시작해도 남는다. 출발지는 mon-net·mon-egress 둘 다(192.168.230.0/23) — alloy 가 mon-net 주소를 출발지로 묶어
보내는 우회도 막는다. 유닛이 실패하면 규칙 없이 docker·alloy 가 뜬다(fail-open) — 아래 확인을 재부팅·docker 재시작 때마다 한다.
```bash
sudo cp deploy/monitoring/imds-block.service /etc/systemd/system/ && sudo systemctl daemon-reload && sudo systemctl enable --now imds-block
sudo iptables -t raw -S PREROUTING | grep 169.254.169.254        # -s 192.168.230.0/23 -d 169.254.169.254/32 -j DROP 한 줄
# 호스트 / 를 alloy(uid·gid 473)가 읽는다 — 473 이 호스트의 docker 그룹이거나 사용자가 아니어야 한다
getent group 473; getent passwd 473       # 둘 다 빈 출력(VM 실측: 없음)
stat -c '%U:%G %a' /run/docker.sock       # root:docker 660 — 어차피 alloy 에는 비재귀 마운트라 /run 이 보이지 않는다
dcm up --no-start --no-deps alloy         # 컨테이너·망(mon-egress)만 만들고 시작하지 않는다 — 의존 컨테이너는 건드리지 않는다
docker inspect spatialcam-prod-alloy-1 --format '{{json .HostConfig.Mounts}}' | grep -o '"Target":"/host/root"[^}]*}[^}]*}'   # "NonRecursive":true 포함
NG=nginx:1.30.8@sha256:755983e0e0e568e4c86297cc91485d7a6f9fb73e42d8a19cdba3eac9e8b8cfc9
docker run --rm --network spatialcam-prod_mon-egress --entrypoint curl $NG -s -m 3 -o /dev/null -w '%{http_code}\n' http://169.254.169.254/latest/meta-data/ ; echo "exit=$?"   # 000, exit 28(막힘)
docker run --rm --network spatialcam-prod_app-net    --entrypoint curl $NG -s -m 3 -o /dev/null -w '%{http_code}\n' http://169.254.169.254/latest/meta-data/   # 401(IMDSv2 — 닿음, server 영향 없음)
sudo iptables -t raw -L PREROUTING -v -n | grep 169.254.169.254   # 패킷 수가 위 mon-egress 시험만큼 늘었는지(VM 실측: curl -m 3 한 번에 +3)
```
적용 뒤 서버의 S3 접근이 그대로인지 7절 smoke check(클립 1건 업로드 → 대시보드 재생)로 실측한다.
**재부팅·docker 재시작 뒤마다**(alloy 는 restart: unless-stopped 라 한 번이라도 시작했으면 다시 뜬다. `--no-start` 로 만들기만 한 alloy 는
뜨지 않는다 — VM 실측):
```bash
systemctl is-active imds-block                                     # active
sudo iptables -t raw -S PREROUTING | grep -c 169.254.169.254       # 1 (0 이면 docker stop spatialcam-prod-alloy-1 → sudo systemctl restart imds-block)
for c in server postgres qdrant alloy; do docker inspect spatialcam-prod-$c-1 --format "$c {{with index .NetworkSettings.Networks \"spatialcam-prod_mon-net\"}}{{.IPAddress}}{{end}}" 2>/dev/null; done
# server .2 · alloy .3 · postgres·qdrant 는 .8–.14 안(서로 바뀌어도 정상 — 13-2 와 같은 판정)
```

**13-5. alloy 기동**
```bash
free -m                                    # available ≥ 1 GB 일 때만
dcm up -d --no-deps alloy                  # 일반 `dc up -d` 로는 뜨지 않는다(profiles: monitoring)
dcm logs --since 3m alloy | grep -E 'level=(error|warn)' | grep -v 'udev' | head   # 없어야 한다(401 이면 토큰·Username, 5xx 면 URL)
docker exec spatialcam-prod-alloy-1 sh -c 'test -e /host/root/run/docker.sock && echo SOCK-VISIBLE || echo no-sock'   # no-sock
docker inspect -f '{{.Name}} {{.HostConfig.CgroupParent}}' $(docker ps -q) | grep -c 'spatialcam-.*\.slice'   # 6(alloy 포함)
docker stats --no-stream spatialcam-prod-alloy-1                  # 메모리 < 384m
```
Grafana Cloud → Explore: `up{job=~"spatialcam-.*"}` 다섯 job(server·postgres·qdrant·host·containers) 모두 1,
`count({__name__=~".+"})`(활성 시리즈)가 계획 수치 안인지(monitoring_plan_V21.md), `count({__name__=~"spatialcam_.*"})`,
검색 한 번 뒤 `spatialcam_search_seconds_count`. 무료 한도가 빠듯하면 config.alloy 의 "검색 구간 히스토그램 버킷" rule 주석을 풀고 `dcm restart alloy`.
alloy 로그에 "statistics indicate some data was not written" 이 매분 나는지도 본다 — 리허설의 Prometheus 3.8 수신기에서는 났지만 데이터는
빠짐없이 들어갔다(응답 헤더 집계 차이로 판단). Grafana Cloud 에서 나면 Explore 의 job 별 시리즈 수를 대조표와 맞춰 본다.
대시보드는 JSON 두 개다 — 각각 Grafana → Dashboards → New → Import, 데이터 소스(변수 ds)는 그 스택의 Prometheus:
- 서버: `deploy/monitoring/grafana-dashboard.json`(uid `spatialcam-overview`, 변수 env).
- 엣지: `deploy/monitoring/grafana-dashboard-edge.json`(uid `spatialcam-edge`, 변수 camera). Jetson 의 Alloy 가 보내는 지표라 서버 Alloy·이 절의
  설정과 무관하다. 엣지 시리즈의 라벨은 camera 하나라 변수 env 로는 고를 수 없다. 엣지가 돌지 않는 동안 로그 기반 패널은 0 또는 빈 값이다.

JSON 이 바뀐 배포 뒤에는 바뀐 쪽을 같은 방법으로 **다시 Import** 한다(uid 가 같아 Import 화면에서 덮어쓰기를 고른다).
지표 이름은 리허설 수신기에서 대조했다(트래픽이 있어야 생기는 수신·gRPC·인덱싱 지표는 첫 업로드 뒤에 채워진다).
컨테이너 패널의 범례는 서비스 이름이다(`count by (name) (container_memory_working_set_bytes{env="prod"})` → 6). 이름은 compose 의
`cgroup_parent` 가 만든 cgroup 경로에서 읽는다(docker 소켓 없음). `id:<12자>` 로 보이는 것은 cgroup_parent 가 없는 컨테이너다.
systemd 가 만든 `spatialcam-*.slice` 단위는 컨테이너를 지워도 재부팅 전까지 빈 채로 남는다(무해 — 지우려면 `sudo systemctl stop <slice>`).

**13-6. 되돌리기** (모니터링만 따로 뺄 수 있다 — 서버·데이터에는 영향 없음)
```bash
docker stop spatialcam-prod-alloy-1        # 비상 정지 — 프로필·compose 와 무관하게 바로
dcm rm -f alloy                            # 수집 중단. 볼륨 alloydata 는 WAL 뿐(지워도 된다: docker volume rm spatialcam-prod_alloydata)
sudo systemctl disable --now imds-block && sudo rm /etc/systemd/system/imds-block.service && sudo systemctl daemon-reload
# (선택) postgres preload 를 빼려면 compose 의 command 를 지우고 dc up -d --no-deps postgres. 확장·계정은 남아도 무해
```
**서버만 되돌리기**(mon-net 주소를 못 받거나 bind 실패로 서버가 뜨지 않을 때) — 파일을 고치지 않는 한 줄:
```bash
dc -f deploy/compose.nomon.yaml up -d --no-deps server    # management 는 컨테이너 안 127.0.0.1:8081, server 는 mon-net 밖. 서비스 정상, 수집만 up=0
```
이 상태에서는 server 를 건드리는 모든 dc 명령에 `-f deploy/compose.nomon.yaml` 을 붙인다(8절 재배포 포함). 원인을 고친 뒤 원래대로:
`dc up -d --no-deps server`.
Grafana Cloud 토큰은 Access Policy 에서 폐기한다 — 단 verify1204 가 같은 서버용 토큰을 쓰는 동안에는 폐기하지 않는다(alloy 만 내린다). 서버 이미지를 되돌려도(8081 없는 옛 이미지) 다른 기능에는 영향이 없다 — server 스크랩만 `up=0`.
