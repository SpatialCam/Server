package com.spatialcam.server.profile;

import java.util.Optional;

import org.springframework.stereotype.Service;

import com.spatialcam.edge.event.v1.ProfileChange;
import com.spatialcam.edge.event.v1.ProfileChangesRequest;
import com.spatialcam.edge.event.v1.ProfileChangesResponse;
import com.spatialcam.edge.event.v1.ProfileRemove;
import com.spatialcam.edge.event.v1.ProfileSyncServiceGrpc;
import com.spatialcam.edge.event.v1.ProfileUpsert;
import com.spatialcam.edge.event.v1.ReIdVector;
import com.spatialcam.server.device.DeviceContext;
import com.spatialcam.server.device.DeviceContext.AuthenticatedDevice;

import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

/**
 * ProfileSyncService.GetProfileChanges — 서버 → 엣지 프로필 동기화(엣지가 묻는 unary polling). 계약: proto "프로필 동기화" 절,
 * 엣지 쪽 의미: Edge src/identity/profile_sync_apply.cpp · src/transmit/profile_sync_agent.cpp (feat/post-freeze).
 *
 * <p>BindableService 빈이라 Spring gRPC 가 자동 등록하고, 전역 기기 인증 interceptor 를 그대로 탄다(면제 목록 없음). 여기서는
 * 본문 camera_id 가 인증된 기기와 같은지만 본다 — 남의 카메라 프로필(이름·임베딩)을 읽지 못하게.
 *
 * <p>상태: camera_id 공백·since 음수 = INVALID_ARGUMENT, 다른 카메라 = PERMISSION_DENIED. 저장소 일시 장애는 예외를 그대로 던져
 * {@link com.spatialcam.server.grpc.TransientStorageExceptionHandler} 가 UNAVAILABLE 로 바꾼다(엣지는 backoff 후 재시도).
 *
 * <p>Upsert 의 embedding·sub_embeddings 는 엣지가 받아 쓰는 조건({@link Embeddings#usableByEdge})을 만족할 때만 싣는다. 아니면 비워
 * 보낸다 — 엣지는 merged_from 이 로컬에 없으면 "아직 매칭 불가" 로 두고 다음 변경을 기다린다(잘못된 벡터로 갤러리를 만들지 않게).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ProfileSyncGrpcService extends ProfileSyncServiceGrpc.ProfileSyncServiceImplBase {

    /**
     * max_changes = 0 일 때. Upsert 하나 = 대표 벡터 + 하위 대표 최대 8개(≈ 2 KB 씩) ≈ 최대 18 KB → 100개 ≈ 1.9 MB.
     * 응답 크기는 저장소가 따로 약 3 MB 로 자른다(spatialcam.profile.sync-page-bytes).
     */
    static final int DEFAULT_MAX_CHANGES = 100;

    /** 엣지가 더 크게 요청해도 이만큼(proto 계약 150) — 150 × 18 KB ≈ 2.8 MB. */
    static final int MAX_CHANGES_LIMIT = 150;

    private final ProfileSyncStore store;

    @Override
    public void getProfileChanges(ProfileChangesRequest request, StreamObserver<ProfileChangesResponse> response) {
        if (request.getCameraId().isBlank()) {
            response.onError(Status.INVALID_ARGUMENT.withDescription("camera_id is empty").asRuntimeException());
            return;
        }
        if (request.getSinceVersion() < 0) {
            response.onError(Status.INVALID_ARGUMENT
                    .withDescription("since_version must be >= 0, got " + request.getSinceVersion()).asRuntimeException());
            return;
        }
        Optional<Status> denied = DeviceContext.checkCamera(request.getCameraId());
        if (denied.isPresent()) {
            log.warn("rejected profile sync for camera='{}': {} (authenticated camera='{}')", request.getCameraId(),
                    denied.get().getCode(), DeviceContext.current().map(AuthenticatedDevice::cameraId).orElse("-"));
            response.onError(denied.get().asRuntimeException());
            return;
        }

        ProfileSyncStore.Page page = store.changes(request.getCameraId(), request.getSinceVersion(),
                pageSize(request.getMaxChanges()));

        ProfileChangesResponse.Builder out = ProfileChangesResponse.newBuilder()
                .setVersion(page.version())
                .setHasMore(page.hasMore())
                .setReset(page.reset());
        for (ProfileSyncStore.Change c : page.changes()) {
            out.addChanges(toProto(c));
        }
        if (!page.changes().isEmpty() || page.reset()) {
            log.info("profile sync camera={} since={} -> {} change(s), version {}{}{}", request.getCameraId(),
                    request.getSinceVersion(), page.changes().size(), page.version(),
                    page.reset() ? " (reset)" : "", page.hasMore() ? " (more)" : "");
        }
        response.onNext(out.build());
        response.onCompleted();
    }

    static int pageSize(int requested) {
        return requested <= 0 ? DEFAULT_MAX_CHANGES : Math.min(requested, MAX_CHANGES_LIMIT);
    }

    private static ProfileChange toProto(ProfileSyncStore.Change c) {
        ProfileChange.Builder b = ProfileChange.newBuilder().setVersion(c.version());
        if (c.deleted()) {
            return b.setRemove(ProfileRemove.newBuilder().setProfileId(c.profileId())
                    .setRebuildVersion(c.rebuildVersion())).build();
        }
        ProfileUpsert.Builder u = ProfileUpsert.newBuilder()
                .setProfileId(c.profileId())
                .setDisplayName(c.name() == null ? "" : c.name())
                .addAllMergedFrom(c.mergedFrom())
                .setRebuildVersion(c.rebuildVersion());
        if (usableEmbedding(c.embedding())) {
            for (float x : c.embedding()) {
                u.addEmbedding(x);
            }
        } else if (c.embedding().length > 0) {
            log.warn("profile {} has an embedding the edge cannot use (dim {}) -> sent without it", c.profileId(),
                    c.embedding().length);
        }
        for (float[] sub : c.subEmbeddings()) {   // 저장소가 이미 쓸 수 있는 것만, 최근부터 최대 8개로 골랐다
            ReIdVector.Builder v = ReIdVector.newBuilder();
            for (float x : sub) {
                v.addValues(x);
            }
            u.addSubEmbeddings(v);
        }
        return b.setUpsert(u).build();
    }

    /** 엣지가 받아 쓰는 벡터인가 — 규칙은 {@link Embeddings#usableByEdge}. */
    static boolean usableEmbedding(float[] v) {
        return Embeddings.usableByEdge(v);
    }
}
