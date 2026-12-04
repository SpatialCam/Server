package com.spatialcam.server.profile;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import com.google.protobuf.ByteString;
import com.spatialcam.edge.event.v1.EventDTO;
import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.edge.event.v1.FallData;
import com.spatialcam.edge.event.v1.UnknownData;

/** raw 정리 규칙만(순수 함수) — 얼굴 사진·Re-ID 벡터만 빠지고 나머지는 그대로. */
class DetectionEraserScrubTests {

    @Test
    void faceDataIsRemovedAndEverythingElseIsKept() throws Exception {
        EventDTO original = EventDTO.newBuilder()
                .setEventId("cam-1-1-7").setCameraId("cam-1").setType(EventType.EVENT_TYPE_UNKNOWN_DETECTED)
                .setTrackId(3).setProfileId("unknown-2").setWallTimeUnixMs(1_796_000_000_000L)
                .setFrameWidth(1280).setFrameHeight(720)
                .setUnknown(UnknownData.newBuilder().setProfileId("unknown-2")
                        .setSnapshotJpeg(ByteString.copyFrom(new byte[] {(byte) 0xFF, (byte) 0xD8, 1, 2, 3}))
                        .addEmbedding(0.6f).addEmbedding(0.8f)
                        .setBestScore(0.42f).setBestProfileId("unknown-1")
                        .setSceneJpeg(ByteString.copyFrom(new byte[] {(byte) 0xFF, (byte) 0xD8, 9, 9})))
                .build();

        byte[] scrubbed = DetectionEraser.scrub("cam-1-1-7", original.toByteArray());
        EventDTO after = EventDTO.parseFrom(scrubbed);

        assertThat(after.getUnknown().getSnapshotJpeg().isEmpty()).isTrue();
        assertThat(after.getUnknown().getEmbeddingCount()).isZero();
        assertThat(after.getUnknown().getSceneJpeg().isEmpty()).isTrue();
        // 사건 기록과 정체성 메타데이터(생체 정보 아님)는 그대로
        EventDTO expected = original.toBuilder()
                .setUnknown(original.getUnknown().toBuilder().clearSnapshotJpeg().clearEmbedding().clearSceneJpeg()).build();
        assertThat(after).isEqualTo(expected);
    }

    @Test
    void eventsWithoutFaceDataAreLeftUntouched() {
        byte[] fall = EventDTO.newBuilder().setEventId("e").setType(EventType.EVENT_TYPE_FALL)
                .setFall(FallData.newBuilder().setAspectAfter(0.5f)).build().toByteArray();
        byte[] alreadyScrubbed = EventDTO.newBuilder().setEventId("u").setType(EventType.EVENT_TYPE_UNKNOWN_DETECTED)
                .setUnknown(UnknownData.newBuilder().setProfileId("unknown-1")).build().toByteArray();

        assertThat(DetectionEraser.scrub("e", fall)).isSameAs(fall);
        assertThat(DetectionEraser.scrub("u", alreadyScrubbed)).isSameAs(alreadyScrubbed);
    }

    @Test
    void unreadableRawIsDroppedBecauseItMayHoldFaceData() {
        byte[] garbage = {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF, 0x0A, 0x7F};

        assertThat(DetectionEraser.scrub("x", garbage)).isEmpty();
    }
}
