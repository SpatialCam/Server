package com.spatialcam.server.clip;

/**
 * 대표 프레임(keyframe)이 있는 클립이 저장됐다(최초 또는 재전송, 행 저장 뒤). 받는 쪽이 그 이벤트가 체류(LOITERING)이면 같은
 * (카메라, episode) 의 다른 이벤트에도 event.updated 를 보낸다 — recording.posterUrl 이 같은 체류 STARTED 의 프레임이라, STARTED
 * 클립이 ENDED·마지막 조각보다 늦게 오면 ENDED 카드의 포스터가 이때 생긴다(12-05 사용자 결정). 그 이벤트 자신은 {@link ClipStored}
 * 가 알린다. 검색 인덱서는 이 신호를 듣지 않는다.
 */
public record StayFrameStored(String eventId, String cameraId) {
}
