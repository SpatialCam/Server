package com.spatialcam.server.event;

/**
 * 체류(LOITERING, episode_id 있음) 이벤트가 처음 저장됐다 — {@link EventRecorded} 와 함께 발행된다(재전송에는 없다). 받는 쪽이 같은
 * (카메라, episode) 의 <b>다른</b> 이벤트에 event.updated 를 보낸다: STARTED 행이 클립보다 늦게 오면 ENDED 카드가 포스터를 받고
 * (검토 S1, 12-05 사용자 결정), ENDED 행이 오면 STARTED 카드가 끝난 recording(outSec·live)을 받는다. episode 를 실어 수신 경로에서
 * DB 를 보지 않고 묶음 키를 만든다. 검색 인덱서는 이 신호를 듣지 않는다.
 */
public record StayEventRecorded(String eventId, String cameraId, String episodeId) {
}
