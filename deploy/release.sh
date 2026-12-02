#!/bin/sh
# 노트북에서 배포 묶음을 만든다(deploy/RUNBOOK.md 2절): 이미지 2개 → ECR, EC2 용 설정 묶음 → S3. EC2 에는 소스가 가지 않는다.
#
#   export AWS_PROFILE=<aws configure sso 로 만든 프로필> ECR_REGISTRY=<계정>.dkr.ecr.ap-northeast-2.amazonaws.com S3_BUCKET=<버킷>
#   aws sso login            # 세션이 끊겼으면
#   sh deploy/release.sh     # spatialcam-server 의 깨끗한 트리에서
#
# 계정 ID·버킷 이름은 레포에 넣지 않는다 — 위 환경 변수로만. 장기 액세스 키를 쓰지 않는다(IAM Identity Center 세션).
# 태그(= 릴리스 이름 REL): 서버 = "<서버 SHA>-<대시보드 SHA>" — 대시보드만 바뀐 배포도 새 태그·새 묶음 키가 되어 옛 것을 덮어쓰지 않는다
# (ECR 이 Mutable 이라 같은 태그를 다시 올리면 되돌릴 이미지가 사라진다). 같은 두 SHA 가 이미 ECR 에 있으면 다시 빌드하지 않는다.
# 임베딩 = embedding/ 트리 해시(코드가 그대로면 다시 올리지 않는다). 출력 마지막의 REL·SUM 두 줄을 EC2 쪽 명령에 그대로 쓴다.
set -eu

: "${ECR_REGISTRY:?set ECR_REGISTRY (<account>.dkr.ecr.<region>.amazonaws.com)}"
: "${S3_BUCKET:?set S3_BUCKET}"
: "${AWS_PROFILE:?set AWS_PROFILE (aws configure sso)}"
REGION=${AWS_REGION:-ap-northeast-2}
export AWS_REGION="$REGION"

cd "$(dirname "$0")/.."
fail() { echo "release: $*" >&2; exit 1; }
DSH=$(cd "${DASHBOARD_DIR:-../spatialcam-dashboard}" && pwd) || fail "dashboard checkout not found (DASHBOARD_DIR)"

case "$ECR_REGISTRY" in *.dkr.ecr."$REGION".amazonaws.com) ;; *) fail "ECR_REGISTRY is not in $REGION" ;; esac
ACCOUNT=${ECR_REGISTRY%%.*}

test -z "$(git status --porcelain)" || fail "server tree is not clean — commit first (the image must match the SHA)"
test -z "$(git -C "$DSH" status --porcelain)" || fail "dashboard tree is not clean"
SHA=$(git rev-parse --short=12 HEAD)
PROTO=$(git rev-parse --short=12 HEAD:proto)
EMB=$(git rev-parse --short=12 HEAD:embedding)
DSHA=$(git -C "$DSH" rev-parse --short=12 HEAD)
REL="$SHA-$DSHA"
test "$(git -C proto rev-parse --short=12 HEAD)" = "$PROTO" || fail "proto submodule is not at the commit's pointer (git submodule update)"
# 배포한 커밋이 원격에 없으면 나중에 그 SHA 를 다시 만들 수 없다 — 막지는 않고 알린다
test -n "$(git branch -r --contains HEAD 2>/dev/null)" || echo "release: WARNING server HEAD $SHA is not on any remote branch (push it)" >&2
test -n "$(git -C "$DSH" branch -r --contains HEAD 2>/dev/null)" || echo "release: WARNING dashboard HEAD $DSHA is not on any remote branch" >&2

aws sts get-caller-identity --query Arn --output text >/dev/null || fail "no AWS session — aws sso login"

# 이 실행의 임시 파일(docker 설정·묶음)은 한 폴더에 두고 끝나면 지운다
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
# docker login 은 임시 DOCKER_CONFIG 에 — 평소 config 의 credsStore(WSL + Docker Desktop 은 desktop.exe = Windows 자격 증명
# 관리자)는 ECR 토큰 크기를 저장하지 못해 "The stub received bad data" 로 실패하고, 저장되는 곳이라도 토큰이 남는다.
# 어느 데몬인지(context)는 바꾸기 전에 고정하고, cli-plugins·buildx·contexts 는 원래 것을 symlink 한다. 토큰은 실행 끝에 지워진다.
[ -n "${DOCKER_HOST:-}" ] || export DOCKER_CONTEXT="${DOCKER_CONTEXT:-$(docker context show)}"
ORIG_DOCKER_CONFIG=${DOCKER_CONFIG:-$HOME/.docker}
mkdir -m 700 "$TMP/docker"
for f in "$ORIG_DOCKER_CONFIG"/* "$ORIG_DOCKER_CONFIG"/.[!.]*; do
    [ -e "$f" ] || [ -L "$f" ] || continue
    [ "${f##*/}" = config.json ] && continue
    ln -s "$f" "$TMP/docker/${f##*/}"
done
(umask 077 && echo '{}' > "$TMP/docker/config.json")
export DOCKER_CONFIG="$TMP/docker"
# 성공 때 나오는 "credentials stored unencrypted" 경고는 위 임시 폴더(0700, 끝나면 삭제) 이야기라 출력하지 않는다
out=$(aws ecr get-login-password | docker login --username AWS --password-stdin "$ECR_REGISTRY" 2>&1) \
    || fail "docker login to ECR failed: $out"
docker buildx version >/dev/null 2>&1 || fail "docker buildx not found under the temporary DOCKER_CONFIG"

# 태그가 ECR 에 있는가: 있음 0 / 없음(ImageNotFoundException) 1 / 그 밖의 오류(권한·세션·리포 없음)는 멈춘다 — "없음" 으로 오해해 덮어쓰지 않게
in_ecr() {
    if out=$(aws ecr describe-images --registry-id "$ACCOUNT" --repository-name "$1" --image-ids imageTag="$2" 2>&1 >/dev/null); then
        return 0
    fi
    case "$out" in
        *ImageNotFoundException*) return 1 ;;
        *) fail "ecr describe-images $1:$2 failed: $out" ;;
    esac
}

# provenance·SBOM attestation 을 붙이지 않는다 — containerd image store 에서는 태그 하나가 index + 자식 manifest 여러 개가 되어
# ECR 수명 주기("최근 5개 유지")가 이미지 수를 다르게 센다. 이미지 하나 = manifest 하나
BUILD="docker build --platform linux/amd64 --provenance=false --sbom=false"

SERVER_IMAGE="$ECR_REGISTRY/spatialcam/server:$REL"
if in_ecr spatialcam/server "$REL"; then
    echo "== server image $SERVER_IMAGE already in ECR (same server and dashboard commits) — not rebuilt"
else
    echo "== dashboard $DSHA: npm ci && npm run build"
    (cd "$DSH" && npm ci && npm run build)
    test -f "$DSH/dist/index.html" || fail "dashboard build produced no index.html"
    echo "== server image $SERVER_IMAGE"
    $BUILD --build-context dashboard="$DSH/dist" \
        --label org.opencontainers.image.revision="$SHA" \
        --label spatialcam.dashboard.revision="$DSHA" \
        --label spatialcam.proto.revision="$PROTO" \
        -t "$SERVER_IMAGE" .
    docker push "$SERVER_IMAGE"
fi

EMBEDDING_IMAGE="$ECR_REGISTRY/spatialcam/embedding:$EMB"
if in_ecr spatialcam/embedding "$EMB"; then
    echo "== embedding image $EMBEDDING_IMAGE already in ECR — not rebuilt"
else
    # 첫 push 는 약 3.9 GB(압축 전) — 집 상향 회선에 따라 수십 분 [추정]. 이후에는 바뀐 layer 만 올라간다
    echo "== embedding image $EMBEDDING_IMAGE"
    $BUILD --label org.opencontainers.image.revision="$EMB" -t "$EMBEDDING_IMAGE" embedding
    docker push "$EMBEDDING_IMAGE"
fi

# EC2 용 설정 묶음: compose·nginx·백업 스크립트·런북·.env 예시·k6 스크립트 + release.env(이미지 태그). .env(비밀값)는 넣지 않는다
WORK="$TMP/work"
mkdir "$WORK"
git archive --format=tar HEAD compose.prod.yaml .env.example deploy eval/load/search_30vu.js eval/load/README.md > "$WORK/bundle.tar"
cat > "$WORK/release.env" <<EOF
SERVER_TAG=$REL
EMBEDDING_TAG=$EMB
SERVER_SHA=$SHA
DASHBOARD_SHA=$DSHA
PROTO_SHA=$PROTO
EOF
tar -rf "$WORK/bundle.tar" -C "$WORK" release.env
gzip -n "$WORK/bundle.tar"
SUM=$(sha256sum "$WORK/bundle.tar.gz" | cut -d' ' -f1)
# 단일 PUT(s3api put-object) — multipart 를 쓰지 않는다(역할·세션에 AbortMultipartUpload 가 없어도 되게)
aws s3api put-object --bucket "$S3_BUCKET" --key "deploy/spatialcam-$REL.tar.gz" --body "$WORK/bundle.tar.gz" >/dev/null

echo
echo "release server=$SHA dashboard=$DSHA embedding=$EMB proto=$PROTO"
echo "REL=$REL"
echo "SUM=$SUM"
