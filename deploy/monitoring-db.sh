#!/bin/sh
# 모니터링용 Postgres 준비(멱등) — pg_stat_statements 확장 + 읽기 전용 통계 계정 spatialcam_monitor(pg_monitor). RUNBOOK 13절.
#   사용: sh deploy/monitoring-db.sh [postgres 컨테이너 이름]      (기본 spatialcam-prod-postgres-1)
#
# Flyway(V22)로 하지 않는 이유(사용자 결정 12-05): 스키마가 아니라 운영 설정이고, 시험용 Postgres 에는 preload 가 없어 넣을 이유가 없다.
# 앞서: compose 의 postgres command 에 shared_preload_libraries=pg_stat_statements 가 들어간 채로 재시작돼 있어야 한다
#       (없으면 확장은 만들어지지만 뷰를 읽을 때 실패한다 — 아래 마지막 확인이 그것을 잡는다).
# 비밀번호는 이 스크립트가 다루지 않는다: 끝에서 psql 의 \password 가 묻는다(화면에 보이지 않고, 셸 기록·명령 인자·서버 로그에
# 평문이 남지 않는다 — 해시로 바꿔 보낸다). 같은 값을 .env 의 MONITOR_DB_PASSWORD 에(영숫자만: openssl rand -hex 24).
# 계정은 통계만 읽는다(pg_monitor = pg_read_all_stats·pg_read_all_settings·pg_stat_scan_tables). 테이블 데이터 권한은 없다.
# compose 의 pg_stat_statements.track_utility=off 가 먼저여야 한다 — on 이면 비밀번호를 바꾸는 ALTER ROLE 문이 리터럴째
# pg_stat_statements 에 남는다(pg_read_all_stats 로 읽힘). 이미 남았다면 SELECT pg_stat_statements_reset(); 뒤 비밀번호를 바꾼다.
set -eu
CONTAINER="${1:-spatialcam-prod-postgres-1}"

# track_utility 가 off 가 아니면 여기서 멈춘다(확장·역할도 만들지 않고 비밀번호 안내도 내지 않는다)
TU=$(docker exec "$CONTAINER" psql -v ON_ERROR_STOP=1 -qtA -U spatialcam -d spatialcam -c "SHOW pg_stat_statements.track_utility" 2>/dev/null || true)
if [ "$TU" != "off" ]; then
    echo "stop: pg_stat_statements.track_utility=${TU:-unknown} (need off)." >&2
    echo "  restart postgres with track_utility=off in compose first (dc up -d --no-deps postgres), then run this again." >&2
    echo "  if a password was already set while it was on: SELECT pg_stat_statements_reset(); then change the password." >&2
    exit 1
fi
# off 이전에 남은 비밀번호 문장(재시작·재생성 뒤에도 남는다 — pg_stat_statements.save=on, pgdata). 확장이 아직 없으면(첫 실행) 0
# 패턴은 PASSWORD 다음 따옴표 리터럴(ALTER/CREATE ROLE … PASSWORD '…') — 앱의 password_hash 컬럼·$n 매개변수 문장은 맞지 않는다
HAS=$(docker exec "$CONTAINER" psql -v ON_ERROR_STOP=1 -qtA -U spatialcam -d spatialcam -c "SELECT to_regclass('pg_stat_statements') IS NOT NULL" 2>/dev/null || echo unknown)
case "$HAS" in
    f) PW=0 ;;   # 확장이 아직 없다(첫 실행) — 남은 문장도 없다. CASE 한 문장으로는 안 된다(없는 뷰는 파싱 단계에서 오류)
    t) PW=$(docker exec "$CONTAINER" psql -v ON_ERROR_STOP=1 -qtA -U spatialcam -d spatialcam -c \
           "SELECT count(*) FROM pg_stat_statements WHERE query ~* '\\mpassword\\M\\s*E?'''" 2>/dev/null || echo unknown) ;;
    *) PW=unknown ;;
esac
if [ "$PW" != "0" ]; then
    echo "stop: pg_stat_statements still holds ${PW} statement(s) mentioning a password (recorded before track_utility=off)." >&2
    echo "  run: SELECT pg_stat_statements_reset();  then run this again, and set a NEW password with \\password (the old one may have been read)." >&2
    exit 1
fi

docker exec -i -e PGOPTIONS="-c client_min_messages=warning" "$CONTAINER" psql -v ON_ERROR_STOP=1 -q -U spatialcam -d spatialcam <<'SQL'
CREATE EXTENSION IF NOT EXISTS pg_stat_statements;
DO $$
BEGIN
  IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname = 'spatialcam_monitor') THEN
    CREATE ROLE spatialcam_monitor LOGIN CONNECTION LIMIT 3;
  END IF;
END $$;
GRANT pg_monitor TO spatialcam_monitor;
ALTER ROLE spatialcam_monitor SET statement_timeout = '5s';
ALTER ROLE spatialcam_monitor SET default_transaction_read_only = on;
SQL

# preload 확인: 뷰를 실제로 읽어 본다(실패하면 compose command·재시작부터)
docker exec -i "$CONTAINER" psql -v ON_ERROR_STOP=1 -qtA -U spatialcam -d spatialcam \
    -c "SELECT 'pg_stat_statements ok, rows=' || count(*) FROM pg_stat_statements" \
    -c "SELECT 'monitor role: login=' || rolcanlogin || ' pg_monitor=' || pg_has_role('spatialcam_monitor', 'pg_monitor', 'member') FROM pg_roles WHERE rolname = 'spatialcam_monitor'"

echo "next: set the password interactively (twice, not shown):"
echo "  docker exec -it $CONTAINER psql -U spatialcam -d spatialcam -c '\\password spatialcam_monitor'"
