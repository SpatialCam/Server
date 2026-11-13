package com.spatialcam.server.unknown;

import com.spatialcam.edge.event.v1.EventDTO;
import com.spatialcam.edge.event.v1.UnknownData;

import java.time.Instant;
import java.util.Optional;

/**
 * EventDTO → UnknownDetection. Unknown payload 가 아니면 empty.
 *
 * <p>type 이 아니라 payload 로 판정한다: type 은 인덱싱용 사본이고, 실제 내용은 oneof 에 있다.
 */
public class UnknownMapper {
    private UnknownMapper(){}

    public static Optional<UnknownDetection> from(EventDTO dto){
        if(dto.getPayloadCase() != EventDTO.PayloadCase.UNKNOWN){
            return Optional.empty();
        }

        UnknownData u = dto.getUnknown();
        // local id: payload 쪽이 원본, 비어있으면 envelop 의 profile_id (엣지는 둘을 같게 채움)
        String localId = !u.getProfileId().isBlank()? u.getProfileId(): dto.getProfileId();
        if(localId.isBlank()){
            return Optional.empty(); // 누구인지 가리킬 수 없는 감지 - 이벤트 행에는 그대로 남는다
        }
        float[] embedding = new float[u.getEmbeddingCount()];
        for(int i = 0; i < embedding.length; i++){
            embedding[i] = u.getEmbedding(i);
        }

        return Optional.of(new UnknownDetection(
                dto.getEventId(),
                dto.getCameraId(),
                localId,
                Instant.ofEpochMilli(dto.getWallTimeUnixMs()),
                embedding,
                u.getBestScore(),
                u.getBestProfileId().isBlank() ? null : u.getBestProfileId()));
    }
}
