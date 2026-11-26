package com.spatialcam.server.event;

import java.time.Instant;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageOrBuilder;
import com.google.protobuf.util.JsonFormat;
import com.spatialcam.edge.event.v1.EventDTO;
import com.spatialcam.edge.event.v1.Rect;

/**
 * EventDTO(생성 코드) → EventRecord(저장 모델) 변환과 최소 검증.
 *
 * forward-compat: 서버가 모르는 enum 값·payload·필드는 거부하지 않는다.
 * enum 은 숫자로 저장하고, 모르는 필드는 raw 바이트에 그대로 남는다.
 */
public final class EventMapper {

    // snake_case 키(proto 필드명 그대로) + 기본값 필드도 출력 (metric_3d=false 가 JSON 에서 사라지지 않게).
    // 모르는 enum 값은 JsonFormat 이 숫자로 출력한다.
    private static final JsonFormat.Printer JSON = JsonFormat.printer()
            .preservingProtoFieldNames()
            .alwaysPrintFieldsWithNoPresence()
            .omittingInsignificantWhitespace();

    private EventMapper() {
    }

    /**
     * 재전송해도 고쳐지지 않는 결함만 검사한다 (→ 호출자가 INVALID_ARGUMENT = 엣지 dead-letter).
     *
     * @return 문제 설명, 정상이면 null
     */
    public static String validate(EventDTO dto) {
        if (dto.getEventId().isBlank()) {
            return "event_id is empty (idempotency key required)";
        }
        if (dto.getCameraId().isBlank()) {
            return "camera_id is empty";
        }
        if (dto.getWallTimeUnixMs() <= 0) {
            return "wall_time_unix_ms must be > 0, got " + dto.getWallTimeUnixMs();
        }
        return null;
    }

    public static EventRecord toRecord(EventDTO dto) {
        return new EventRecord(
                dto.getEventId(),
                dto.getCameraId(),
                dto.getTypeValue(),               // getType() 아님: UNRECOGNIZED 도 원래 숫자 보존
                dto.getTrackId(),
                dto.getClassId(),
                dto.hasBox() ? toBox(dto.getBox()) : null,
                zeroToNull(dto.getFrameWidth()),  // 0 = 모름 (구 엣지·관측 단절 Ended)
                zeroToNull(dto.getFrameHeight()),
                emptyToNull(dto.getSemanticTag()),
                emptyToNull(dto.getProfileId()),
                dto.getProfileKnown(),
                payloadJson(dto),
                Instant.ofEpochMilli(dto.getWallTimeUnixMs()),
                dto.toByteArray());               // 모르는 필드 포함 원본 보존
    }

    private static int[] toBox(Rect r) {
        return new int[] {r.getX(), r.getY(), r.getWidth(), r.getHeight()};
    }

    /** oneof 를 JSON 으로. 대용량 필드(snapshot JPEG, 512-d embedding)는 raw 에만 남긴다. */
    private static String payloadJson(EventDTO dto) {
        return switch (dto.getPayloadCase()) {
            case LOITERING -> print(dto.getLoitering());
            case FALL -> print(dto.getFall());
            case TRANSIT -> print(dto.getTransit());
            case UNKNOWN -> print(dto.getUnknown().toBuilder()
                    .clearSnapshotJpeg()
                    .clearEmbedding());
            // PAYLOAD_NOT_SET: 미설정이거나, 엣지가 추가한 새 oneof 멤버를 서버가 아직 모름(→ raw 에 보존)
            case PAYLOAD_NOT_SET -> null;
        };
    }

    private static String print(MessageOrBuilder m) {
        try {
            return JSON.print(m);
        } catch (InvalidProtocolBufferException e) {
            // Any 타입이 없는 스키마라 발생하지 않아야 함 — 발생하면 서버 버그
            throw new IllegalStateException("payload JSON print failed", e);
        }
    }

    private static String emptyToNull(String s) {
        return s.isEmpty() ? null : s;
    }

    private static Integer zeroToNull(int v) {
        return v == 0 ? null : v;
    }
}
