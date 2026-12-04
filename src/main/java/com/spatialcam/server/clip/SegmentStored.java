package com.spatialcam.server.clip;

import java.util.List;

/** 연속 녹화 조각 저장(커밋 뒤) — 받는 쪽이 그 조각에 적힌 체류의 이벤트에 event.updated 를 보낸다. */
public record SegmentStored(String cameraId, List<String> episodeIds) {
}
