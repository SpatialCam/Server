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
DIR="$HOME/backups"
STAMP=$(date -u +%Y%m%dT%H%M%SZ)
FILE="$DIR/spatialcam-$STAMP.dump"

mkdir -p "$DIR"
chmod 700 "$DIR"
trap 'rm -f "$FILE.part"' EXIT

docker exec "$CONTAINER" pg_dump -U spatialcam -Fc spatialcam > "$FILE.part"
if [ ! -s "$FILE.part" ]; then
    echo "$STAMP backup FAILED: empty dump" >&2
    exit 1
fi
mv "$FILE.part" "$FILE"
aws s3 cp --only-show-errors "$FILE" "s3://$BUCKET/backups/spatialcam-$STAMP.dump"
rm -f "$FILE"
echo "$STAMP backup ok s3://$BUCKET/backups/spatialcam-$STAMP.dump"
