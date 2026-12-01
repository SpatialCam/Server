-- 엣지 gRPC 기기 인증(design/edge/grpc_security.md): 기기가 마지막으로 인증에 성공한 시각.
-- null = 아직 한 번도 연결하지 않음. 쓰기는 기기마다 일정 간격(기본 60 s)에 한 번으로 묶는다 — 매 RPC 마다 쓰지 않는다.
-- 한계: 엣지는 사건이 있을 때만 호출하므로 "마지막 활동" 이지 생존 신호(heartbeat)가 아니다.
alter table cameras add column last_seen_at timestamptz;
