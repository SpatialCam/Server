package com.spatialcam.server.unknown;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.google.protobuf.ByteString;
import com.spatialcam.edge.event.v1.EventDTO;
import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.edge.event.v1.UnknownData;
import com.spatialcam.server.S3TestcontainersConfiguration;
import com.spatialcam.server.TestcontainersConfiguration;
import com.spatialcam.server.event.EventRecord;
import com.spatialcam.server.event.EventStore;
import com.spatialcam.server.storage.S3Properties;

import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;

/**
 * 업로드 도중 그 사람이 지워진 경우(V12): materializer 가 raw 를 읽은 뒤 삭제가 커밋되면, 업로드 쪽은 상태를 덮어쓰지 않고
 * 방금 올린 사진을 지운다. 설정은 ProfileErasureTests 와 같게 둬 테스트 컨텍스트를 함께 쓴다(주기 sweep 은 꺼짐).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.grpc.server.port=0",
        "spatialcam.auth.jwt-secret=dGVzdC1qd3Qtc2VjcmV0LTAxMjM0NTY3ODlhYmNkZWY=",
        "spatialcam.profile.erase-initial-delay-ms=3600000",
        "spatialcam.unknown.snapshot-retry-ms=3600000",
        "spatialcam.s3.timeout=3s"
})
@Import({TestcontainersConfiguration.class, S3TestcontainersConfiguration.class})
class SnapshotMaterializerRaceTests {

    @Autowired
    JdbcClient jdbc;

    @Autowired
    EventStore events;

    @Autowired
    UnknownStore unknowns;

    @Autowired
    S3Client s3;

    @Autowired
    S3Properties s3Props;

    @Autowired
    SnapshotMaterializer materializer;

    @Test
    void personDeletedWhileUploadingLeavesNoPhotoBehind() {
        String id = "test-" + UUID.randomUUID();
        String camera = "cam-" + UUID.randomUUID();
        Instant at = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        byte[] raw = EventDTO.newBuilder().setEventId(id).setCameraId(camera)
                .setType(EventType.EVENT_TYPE_UNKNOWN_DETECTED).setWallTimeUnixMs(at.toEpochMilli())
                .setUnknown(UnknownData.newBuilder().setProfileId("unknown-1")
                        .setSnapshotJpeg(ByteString.copyFrom(new byte[] {(byte) 0xFF, (byte) 0xD8, 4, 2})))
                .build().toByteArray();
        events.saveIfAbsent(new EventRecord(id, camera, EventType.EVENT_TYPE_UNKNOWN_DETECTED.getNumber(), 1, 0,
                null, null, null, null, "unknown-1", false, null, at, raw, List.of()));
        unknowns.insertIfAbsent(new UnknownDetection(id, camera, "unknown-1", at, new float[512], -1f, null));
        // 업로더가 raw(사진 있음)를 읽은 뒤 삭제가 커밋된 모양: 상태만 deleted (raw 정리 전의 사본을 업로더가 들고 있음)
        jdbc.sql("update unknowns set snapshot_status = 'deleted' where event_id = ?").param(id).update();

        materializer.materialize(id);

        assertThatThrownBy(() -> s3.headObject(b -> b.bucket(s3Props.bucket()).key("snapshots/" + id + ".jpg")))
                .isInstanceOf(NoSuchKeyException.class);   // 올렸다가 바로 지움
        assertThat(jdbc.sql("select snapshot_status from unknowns where event_id = ?").param(id)
                .query(String.class).single()).isEqualTo("deleted");
    }
}
