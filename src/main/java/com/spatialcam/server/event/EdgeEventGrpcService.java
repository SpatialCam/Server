package com.spatialcam.server.event;

import java.util.Optional;

import org.springframework.context.ApplicationEventPublisher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import com.spatialcam.edge.event.v1.Ack;
import com.spatialcam.edge.event.v1.ClipChunk;
import com.spatialcam.edge.event.v1.EdgeEventServiceGrpc;
import com.spatialcam.edge.event.v1.EventDTO;
import com.spatialcam.edge.event.v1.EventType;
import com.spatialcam.server.clip.ClipReceiver;
import com.spatialcam.server.device.DeviceContext;
import com.spatialcam.server.device.DeviceContext.AuthenticatedDevice;
import com.spatialcam.server.metrics.AppMetrics;
import com.spatialcam.server.metrics.AppMetrics.IngestKind;
import com.spatialcam.server.metrics.AppMetrics.IngestResult;
import com.spatialcam.server.unknown.UnknownIngest;

import io.grpc.Status;
import io.grpc.stub.StreamObserver;

/**
 * EdgeEventService gRPC 어댑터. BindableService 빈이므로 Spring gRPC 가 서버에 자동 등록한다.
 *
 * <p>엣지 at-least-once 의 짝:
 * <ul>
 *   <li>저장(커밋) 완료 후에만 ack — 커밋 전 ack 는 서버 크래시 시 유실</li>
 *   <li>중복 event_id 도 accepted=true — false 면 엣지가 dead-letter 로 버린다</li>
 *   <li>모르는 enum 값도 accepted=true (forward-compat)</li>
 * </ul>
 * <p>저장소 예외는 여기서 잡지 않는다. 그대로 던지면
 * {@link com.spatialcam.server.grpc.TransientStorageExceptionHandler} 가 일시 장애를
 * UNAVAILABLE 로 바꾼다. 예외가 나면 onNext(ack) 에 도달하지 않으므로 "커밋 실패 = ack 없음" 이 보장된다.
 *
 * <p>UnknownDetected 이벤트는 저장 후 {@link UnknownIngest} 가 후보 목록에 올린다(ack 전, DB 만 — 스냅샷 업로드는 비동기).
 *
 * <p>StreamVideoClip(client-streaming)은 스트림마다 {@link ClipReceiver} 가 만든 수신기에 맡긴다.
 *
 * <p>기기 인증은 이 서비스에 오기 전에 끝났다(DeviceAuthInterceptor). 여기서는 본문 camera_id 가 인증된 기기와 같은지만
 * 본다({@link DeviceContext#checkCamera}) — 형식 검사(INVALID_ARGUMENT) 뒤, 저장 전.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EdgeEventGrpcService extends EdgeEventServiceGrpc.EdgeEventServiceImplBase {

    private static final Ack ACCEPTED = Ack.newBuilder().setAccepted(true).build();

    private final EventStore store;
    private final ClipReceiver clipReceiver;
    private final UnknownIngest unknownIngest;
    private final ApplicationEventPublisher events;
    private final AppMetrics metrics;

    @Override
    public void sendMetadata(EventDTO request, StreamObserver<Ack> responseObserver) {
        String problem = EventMapper.validate(request);
        if (problem != null) {
            log.warn("rejected event id='{}' camera='{}': {}",
                    request.getEventId(), request.getCameraId(), problem);
            metrics.ingest(IngestKind.EVENT, IngestResult.REJECTED);
            responseObserver.onError(
                    Status.INVALID_ARGUMENT.withDescription(problem).asRuntimeException());
            return;
        }

        // 본문 camera_id = 인증된 기기, event_id 접두어 = "<인증된 camera_id>-" 여야 한다
        // (다르면 PERMISSION_DENIED — 엣지는 이 레코드만 dead-letter)
        Optional<Status> denied = DeviceContext.checkCamera(request.getCameraId())
                .or(() -> DeviceContext.checkEventId(request.getEventId()));
        if (denied.isPresent()) {
            log.warn("rejected event id='{}': {} (authenticated camera='{}')", request.getEventId(),
                    denied.get().getCode(), DeviceContext.current().map(AuthenticatedDevice::cameraId).orElse("-"));
            metrics.ingest(IngestKind.EVENT, IngestResult.REJECTED);
            responseObserver.onError(denied.get().asRuntimeException());
            return;
        }

        if (request.getPresentCount() > EventMapper.MAX_PRESENT) {
            log.warn("event id={} has {} scene companions; storing the first {}",
                    request.getEventId(), request.getPresentCount(), EventMapper.MAX_PRESENT);
        }

        if (request.getType() == EventType.UNRECOGNIZED) {
            log.info("event id={} has type={} unknown to this server; storing as-is",
                    request.getEventId(), request.getTypeValue());
        }

        // 지운 사람의 늦게 온 감지면 얼굴 데이터를 뺀 사본으로 저장한다(raw 에 한 번도 들어가지 않게, 사용자 결정 12-03)
        EventDTO event = unknownIngest.withoutErasedFaceData(request);
        EventRecord record = EventMapper.toRecord(event);
        boolean inserted = store.saveIfAbsent(record);  // 반환 = 커밋 완료

        if (inserted) {
            metrics.ingest(IngestKind.EVENT, IngestResult.STORED);
            log.info("stored event id={} camera={} type={} wall_ms={}",
                    request.getEventId(), request.getCameraId(),
                    request.getTypeValue(), request.getWallTimeUnixMs());
            publishSafely(new EventRecorded(request.getEventId(), request.getCameraId(), request.getTypeValue()));
            // episode_id 는 이벤트 저장에는 검사하지 않지만(거부하면 dead-letter), 신호 묶음 키로 쓰므로 조각과 같은 형식일 때만
            String episode = request.getLoitering().getEpisodeId();
            if (request.getType() == EventType.EVENT_TYPE_LOITERING && !episode.isBlank()
                    && com.spatialcam.server.clip.SegmentIngest.asciiWithin(episode)) {
                publishSafely(new StayEventRecorded(request.getEventId(), request.getCameraId(),
                        request.getLoitering().getEpisodeId()));
            }
        } else if (store.deleted(record)) {
            // 사용자가 지운 이벤트(또는 지운 체류의 이벤트)의 재전송·늦은 도착 — 저장하지 않고 받은 것으로 응답한다. 거부하면 엣지가
            // dead-letter 로 보내거나 계속 재전송한다. 감지 행(unknowns)도 만들지 않는다: 이벤트 없는 감지가 후보 목록에 다시 나타난다.
            store.rememberDeleted(record);   // 지운 체류의 새 event_id — 그 클립도 막히게
            metrics.ingest(IngestKind.EVENT, IngestResult.DELETED);
            log.info("event id={} camera={} was deleted by its owner -> ack without storing",
                    request.getEventId(), request.getCameraId());
            responseObserver.onNext(ACCEPTED);
            responseObserver.onCompleted();
            return;
        } else {
            // 이미 있는 event_id 가 다른 카메라의 것이면 재전송이 아니다 — 받은 척하지 않고(남의 행은 그대로) 거부한다.
            // 아래 UnknownIngest 도 타지 않는다: 남의 이벤트 id 로 감지 행을 만들면 사진 업로드·프로필 삭제 정리가 남의 events.raw 를
            // 읽고 고친다(사용자 격리, 12-03). 정상 엣지는 event_id 앞에 자기 camera_id 를 붙이므로(proto 형식) 일어나지 않는다.
            Optional<String> owner = store.cameraOf(request.getEventId());
            if (owner.isPresent() && !owner.get().equals(request.getCameraId())) {
                log.warn("rejected event id={} from camera={}: event_id belongs to another camera",
                        request.getEventId(), request.getCameraId());
                metrics.ingest(IngestKind.EVENT, IngestResult.REJECTED);
                responseObserver.onError(Status.PERMISSION_DENIED
                        .withDescription("event_id belongs to another camera").asRuntimeException());
                return;
            }
            metrics.ingest(IngestKind.EVENT, IngestResult.DUPLICATE);
            log.info("duplicate event id={} (already stored) -> ack", request.getEventId());
        }

        // 중복이어도 호출: events 만 커밋되고 죽었던 경우를 재전송이 메운다 (내부 INSERT 도 멱등)
        unknownIngest.onEventStored(event);

        responseObserver.onNext(ACCEPTED);
        responseObserver.onCompleted();
    }

    /** 피드 갱신 신호 — 부가 기능이라 실패가 ack 를 막으면 안 된다 (구독자는 전송을 별도 스레드로 넘긴다). */
    private void publishSafely(Object event) {
        try {
            events.publishEvent(event);
        } catch (RuntimeException e) {
            log.warn("event change signal failed ({}): {}", event, e.toString());
        }
    }

    @Override
    public StreamObserver<ClipChunk> streamVideoClip(StreamObserver<Ack> responseObserver) {
        return clipReceiver.open(responseObserver);
    }
}