#!/bin/sh
# Postgres 백업 — pg_dump(custom 형식) → S3 backups/ 접두사. deploy/RUNBOOK.md 10절.
#   사용: sh deploy/backup.sh <버킷>
# 업로드는 호스트 AWS CLI 가 인스턴스 역할로(정적 키 없음). 덤프가 비어 있거나 어느 단계든 실패하면 올리지 않고 0 이 아닌 코드로 끝난다.
# 로컬 사본은 업로드 성공 뒤 지운다(디스크·유출 면적). cron 에서 % 를 쓰지 않도록 날짜는 이 스크립트가 만든다.
set -eu
umask 077
PATH=/usr/local/bin:/usr/bin:/bin:/snap/bin

BUCKET="${1:?usage: backup.sh <bucket>}"
CONTAINER=spatialcam-prod-postgres-1
# 리전을 박아 둔다 — CLI 기본(us-east-1)으로 가면 관리 계정 SCP(RegionFloor)에 막혀 AccessDenied
export AWS_DEFAULT_REGION="${AWS_DEFAULT_REGION:-ap-northeast-2}"
DIR="$HOME/backups"
STAMP=$(date -u +%Y%m%dT%H%M%SZ)
FILE="$DIR/spatialcam-$STAMP.dump"

mkdir -p "$DIR"
chmod 700 "$DIR"
STEP=start
# 어느 단계에서 끝나든 .part 를 지우고, 실패면 무엇이 실패했는지 한 줄(cron 로그 = backup.log 에서 찾는다)
trap 'rc=$?; rm -f "$FILE.part"; [ "$rc" -eq 0 ] || echo "$STAMP backup FAILED at $STEP (exit $rc)" >&2' EXIT

STEP=pg_dump
docker exec "$CONTAINER" pg_dump -U spatialcam -Fc spatialcam > "$FILE.part"
STEP=check
if [ ! -s "$FILE.part" ]; then
    echo "$STAMP empty dump" >&2
    exit 1
fi
mv "$FILE.part" "$FILE"
STEP=upload
# 단일 PUT(s3api put-object, 5 GB 까지) — aws s3 cp 는 8 MB 를 넘으면 multipart 로 바꾸고, 실패 때 부르는 AbortMultipartUpload 는
# 역할에 없다(미완료 조각은 버킷 수명 주기가 1일 뒤 정리). 덤프는 이 규모에서 수 MB~수백 MB
aws s3api put-object --bucket "$BUCKET" --key "backups/spatialcam-$STAMP.dump" --body "$FILE" >/dev/null
rm -f "$FILE"
# 업로드에 실패해 남은 로컬 사본은 7일 뒤 지운다(디스크가 조용히 차지 않게)
STEP=prune
find "$DIR" -name 'spatialcam-*.dump' -mtime +7 -delete
echo "$STAMP backup ok s3://$BUCKET/backups/spatialcam-$STAMP.dump"
