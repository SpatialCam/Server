package com.spatialcam.server.unknown;

import com.google.protobuf.InvalidProtocolBufferException;
import com.spatialcam.edge.event.v1.EventDTO;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 기동 시: UnknownDetected 이벤트 행은 있는데 unknowns 행이 없는 것을 채운다.
 *
 * <p>대상: (1) 이 기능 이전(1~3단계)에 수신된 Unknown — 그때는 events.raw 에만 원본을 남겼다.
 * (2) events 커밋 직후 서버가 죽고 엣지 재전송도 오지 않은 경우.
 * 스냅샷은 pending 으로 들어가 {@link SnapshotMaterializer} 의 sweep 이 옮긴다.
 *
 * <p>알림은 보내지 않는다 — 과거 감지 수십 건이 한꺼번에 "새 사람" 알림으로 쏟아지지 않게.
 * 후보 목록에는 그대로 나타난다.
 */

@Slf4j
@Component
@RequiredArgsConstructor
public class UnknownBackfill implements ApplicationRunner {

    private static final int BATCH = 200;
    private final UnknownStore unknowns;

    @Override
    public void run(ApplicationArguments args) throws Exception {
        try{
            int filled = backfill();
            if (filled > 0) {
                log.info("backfilled {} unknown candidates from stored events", filled);
            }
        } catch (RuntimeException e){
            log.warn("unknown backfill skipped: {}", e.toString());
        }
    }

    int backfill(){
        int total = 0;
        while (true) {
            List<byte[]> batch = unknowns.findUnindexedUnknownEvents(BATCH);
            int recorded = 0;
            for(byte[] raw : batch){
                try{
                    var detection = UnknownMapper.from(EventDTO.parseFrom(raw));
                    if(detection.isEmpty()){
                        continue;
                    }
                    UnknownStore.Recorded result = unknowns.record(detection.get());
                    if(result == UnknownStore.Recorded.ERASED){
                        unknowns.scrubRaw(detection.get().eventId());   // 지운 사람 — raw 의 얼굴 데이터도 남기지 않는다
                    }
                    if(result != UnknownStore.Recorded.DUPLICATE){
                        recorded++;
                    }
                } catch (InvalidProtocolBufferException e){
                    log.warn("skipping unreadable stored event: {}", e.getMessage());
                }
            }
            total+=recorded;
            // 해석 불가, local id 없음 행은 계속 조회되므로, 새로 채운 게 없으면 멈춤
            if(batch.size() < BATCH || recorded == 0){
                return total;
            }
        }
    }

}
