package com.spatialcam.server.clip;

import java.util.List;

/**
 * 클립 메타 영속화 포트.
 */
public interface ClipStore {

    /** {@link #save} 의 결과. */
    enum Saved {
        /** 처음 저장. */
        FIRST,
        /** 재전송(같은 대표 event_id). */
        AGAIN,
        /** 이 클립을 쓰는 이벤트(대표와 연결 전부)를 사용자가 지웠다 — 행을 쓰지 않고, 올라온 오브젝트는 삭제 대기열에 적었다. */
        DELETED
    }

    /**
     * event_id 기준 upsert. 재전송(같은 event_id)은 덮어쓴다. 클립 행과 연결({@link ClipRecord#extraEventIds()})은
     * 한 트랜잭션 — "클립 행이 있으면 그 헤더의 연결도 있다". 연결은 이번 목록으로 바뀐다(목록에 없는 옛 연결은 지운다).
     * 그 클립의 잠금 {@link #lockKey} 안에서 한다 — 삭제·스토리지 purger 와 같은 잠금이라 "지운 이벤트인지 확인 → 행 쓰기" 가
     * 삭제와 섞이지 않는다.
     *
     * <p>지운 이벤트(V23): 연결은 지운 이벤트를 빼고 남긴다. 대표가 지워졌으면 대표 프레임(keyframe)은 저장하지 않는다(그 이벤트의
     * 판정 프레임이고 연결 이벤트는 쓰지 않는다) — keyframe_key 를 null 로 쓰고 올라온 오브젝트를 삭제 대기열에 적는다. 대표와 연결이
     * 모두 지워졌으면 행을 쓰지 않는다({@link Saved#DELETED}).
     *
     * <p>반환 시점에 커밋 완료 — 호출자는 반환 직후 ack 를 보낸다.
     *
     * <p>기존 행의 카메라가 다르면 갱신하지 않고 {@link ClipOwnershipConflict} (연결도 쓰지 않는다 — 롤백).
     */
    Saved save(ClipRecord clip);

    /** @return true = 최초 수신, false = 재전송(또는 지운 이벤트의 클립이라 저장하지 않음) */
    default boolean upsert(ClipRecord clip) {
        return save(clip) == Saved.FIRST;
    }

    /**
     * 오브젝트를 올리기 전의 사전 확인: 대표와 연결 이벤트가 모두 지워졌는가. 잠금 없이 보는 값이라 {@link #save} 가 잠금 안에서
     * 다시 확인한다 — 여기서는 지운 클립의 재전송마다 업로드를 되풀이하지 않게만 한다.
     */
    boolean allDeleted(String eventId, String cameraId, List<String> extraEventIds);

    /** 그 클립(카메라 + 대표 event_id)의 advisory lock 문자열 — 수신·삭제·스토리지 purger 가 같이 쓴다. */
    static String lockKey(String cameraId, String eventId) {
        return "clip:" + cameraId + "/" + eventId;
    }

    /**
     * 이 event_id 가 다른 카메라의 것인가 — 다른 카메라의 클립 행 또는 이벤트 행이 있다. 오브젝트를 올리기 <b>전에</b> 본다.
     * 동시에 들어온 경쟁은 {@link #upsert} 의 카메라 조건과 카메라별 오브젝트 키가 막는다.
     */
    boolean ownedByAnotherCamera(String eventId, String cameraId);
}