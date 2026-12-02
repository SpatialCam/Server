#!/bin/sh
# 노트북에서 배포 묶음을 만든다(deploy/RUNBOOK.md 2절): 이미지 2개 → ECR, EC2 용 설정 묶음 → S3. EC2 에는 소스가 가지 않는다.
#
#   export AWS_PROFILE=<aws configure sso 로 만든 프로필> ECR_REGISTRY=<계정>.dkr.ecr.ap-northeast-2.amazonaws.com S3_BUCKET=<버킷>
#   aws sso login            # 세션이 끊겼으면
#   sh deploy/release.sh     # spatialcam-server 의 깨끗한 트리에서
#
# 계정 ID·버킷 이름은 레포에 넣지 않는다 — 위 환경 변수로만. 장기 액세스 키를 쓰지 않는다(IAM Identity Center 세션).
# 태그: 서버 = 서버 커밋 SHA(대시보드·proto SHA 는 이미지 라벨과 release.env), 임베딩 = embedding/ 트리 해시(코드가 그대로면 다시 올리지 않는다).
# 출력 마지막의 SHA·sha256 두 줄을 EC2 쪽 명령에 그대로 쓴다.
set -eu

: "${ECR_REGISTRY:?set ECR_REGISTRY (<account>.dkr.ecr.<region>.amazonaws.com)}"
: "${S3_BUCKET:?set S3_BUCKET}"
: "${AWS_PROFILE:?set AWS_PROFILE (aws configure sso)}"
REGION=${AWS_REGION:-ap-northeast-2}
DSH=${DASHBOARD_DIR:-../spatialcam-dashboard}
export AWS_REGION="$REGION"

cd "$(dirname "$0")/.."
fail() { echo "release: $*" >&2; exit 1; }

test -z "$(git status --porcelain)" || fail "server tree is not clean — commit first (the image must match the SHA)"
test -z "$(git -C "$DSH" status --porcelain)" || fail "dashboard tree is not clean"
SHA=$(git rev-parse --short=12 HEAD)
PROTO=$(git rev-parse --short=12 HEAD:proto)
EMB=$(git rev-parse --short=12 HEAD:embedding)
DSHA=$(git -C "$DSH" rev-parse --short=12 HEAD)
test "$(git -C proto rev-parse --short=12 HEAD)" = "$PROTO" || fail "proto submodule is not at the commit's pointer (git submodule update)"
case "$ECR_REGISTRY" in *.dkr.ecr."$REGION".amazonaws.com) ;; *) fail "ECR_REGISTRY is not in $REGION" ;; esac

aws sts get-caller-identity --query Arn --output text >/dev/null || fail "no AWS session — aws sso login"
aws ecr get-login-password | docker login --username AWS --password-stdin "$ECR_REGISTRY" >/dev/null

echo "== dashboard $DSHA: npm ci && npm run build"
(cd "$DSH" && npm ci && npm run build)
test -f "$DSH/dist/index.html" || fail "dashboard build produced no index.html"

SERVER_IMAGE="$ECR_REGISTRY/spatialcam/server:$SHA"
echo "== server image $SERVER_IMAGE"
docker build --platform linux/amd64 --build-context dashboard="$DSH/dist" \
    --label org.opencontainers.image.revision="$SHA" \
    --label spatialcam.dashboard.revision="$DSHA" \
    --label spatialcam.proto.revision="$PROTO" \
    -t "$SERVER_IMAGE" .
docker push "$SERVER_IMAGE"

EMBEDDING_IMAGE="$ECR_REGISTRY/spatialcam/embedding:$EMB"
if aws ecr describe-images --repository-name spatialcam/embedding --image-ids imageTag="$EMB" >/dev/null 2>&1; then
    echo "== embedding image $EMBEDDING_IMAGE already in ECR — not rebuilt"
else
    # 첫 push 는 약 3.9 GB(압축 전) — 집 상향 회선에 따라 수십 분 [추정]. 이후에는 바뀐 layer 만 올라간다
    echo "== embedding image $EMBEDDING_IMAGE"
    docker build --platform linux/amd64 --label org.opencontainers.image.revision="$EMB" -t "$EMBEDDING_IMAGE" embedding
    docker push "$EMBEDDING_IMAGE"
fi

# EC2 용 설정 묶음: compose·nginx·백업 스크립트·런북·.env 예시 + release.env(이미지 태그). .env(비밀값)는 넣지 않는다
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
git archive --format=tar HEAD compose.prod.yaml .env.example deploy > "$WORK/bundle.tar"
cat > "$WORK/release.env" <<EOF
SERVER_TAG=$SHA
EMBEDDING_TAG=$EMB
DASHBOARD_SHA=$DSHA
PROTO_SHA=$PROTO
EOF
tar -rf "$WORK/bundle.tar" -C "$WORK" release.env
gzip -n "$WORK/bundle.tar"
SUM=$(sha256sum "$WORK/bundle.tar.gz" | cut -d' ' -f1)
# 단일 PUT(s3api put-object) — multipart 를 쓰지 않는다(역할·세션에 AbortMultipartUpload 가 없어도 되게)
aws s3api put-object --bucket "$S3_BUCKET" --key "deploy/spatialcam-$SHA.tar.gz" --body "$WORK/bundle.tar.gz" >/dev/null

echo
echo "release server=$SHA embedding=$EMB dashboard=$DSHA proto=$PROTO"
echo "REL=$SHA"
echo "SUM=$SUM"
