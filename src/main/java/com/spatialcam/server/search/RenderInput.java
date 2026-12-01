package com.spatialcam.server.search;

import java.util.List;

/**
 * 문장 렌더링의 입력 — Postgres 원본에서 읽은 정형 값만(rag_design 5절). 이름은 읽는 시점에 공통 규칙
 * ({@link com.spatialcam.server.profile.LocalIdResolution}: 발생 시각 기준, 사람 클래스만)으로 이미 풀려 있다.
 * 시간·장소·좌표·수치 임계는 넣지 않는다(시간은 필터 담당, 좌표는 의미 없음).
 *
 * <p>개인정보: 사람 이름이 들어 있다 — 로그에 남기지 않는다(rag_design 12절). 실수로 로그·예외 메시지에 찍혀도 이름이
 * 나가지 않게 toString 은 이름을 빼고 출력한다.
 *
 * @param eventId        이벤트 id
 * @param cameraId       카메라 id
 * @param type           proto EventType 숫자
 * @param phase          Loitering 단계 (Loitering 이 아니면 null). 구 엣지의 UNSPECIFIED 는 STARTED 로 읽는다(proto 주석)
 * @param dwellSec       Loitering 머문 시간(초), 모르면 null
 * @param observationCut Loitering ENDED 가 관측 단절(카메라 입력 중단)로 닫혔음 — 엣지 태그 문구로 판별
 * @param transitEnd     Transit 끝 (Transit 이 아니면 null)
 * @param subject        주체
 * @param companions     동반 대상 (주체 제외, 엣지 순서 그대로 — 정렬은 렌더러가 한다)
 * @param profileVersion 이 입력을 읽기 시작할 때의 camera_profile_versions.version (없으면 0). 이름보다 먼저(같은 문장에서)
 *                       읽는다 → 렌더링 중 이름이 바뀌면 옛 version 이 기록돼 다음 비교에서 다시 렌더링된다
 * @param places         주체의 가구 기준 위치(event_places, 엣지가 확실한 순 — ordinal 순). 박스는 읽지 않는다(V14 메모: 좌표 범위
 *                       미검사 — 문장에는 관계만 쓴다). 없으면 빈 목록
 * @param tagOverride    사용자가 고친 설명(event_tag_overrides, 6-3 D) — 있으면 템플릿 대신 이 문장. 없으면 null
 */
public record RenderInput(String eventId, String cameraId, int type,
                          Phase phase, Double dwellSec, boolean observationCut, TransitEnd transitEnd,
                          Party subject, List<Party> companions, long profileVersion, List<Place> places,
                          String tagOverride) {

    public RenderInput {
        companions = List.copyOf(companions);
        places = places == null ? List.of() : List.copyOf(places);
    }

    /** 수정본 없이. */
    public RenderInput(String eventId, String cameraId, int type, Phase phase, Double dwellSec, boolean observationCut,
                       TransitEnd transitEnd, Party subject, List<Party> companions, long profileVersion,
                       List<Place> places) {
        this(eventId, cameraId, type, phase, dwellSec, observationCut, transitEnd, subject, companions, profileVersion,
                places, null);
    }

    /** 가구 위치 없이. */
    public RenderInput(String eventId, String cameraId, int type, Phase phase, Double dwellSec, boolean observationCut,
                       TransitEnd transitEnd, Party subject, List<Party> companions, long profileVersion) {
        this(eventId, cameraId, type, phase, dwellSec, observationCut, transitEnd, subject, companions, profileVersion,
                List.of());
    }

    /**
     * 가구·고정물 하나와 주체의 관계.
     *
     * @param classId  COCO id
     * @param relation proto PlaceRelation 숫자(1 ON 위, 2 IN_FRONT 앞, 그 밖 = 렌더러가 모름 → 생략)
     */
    public record Place(int classId, int relation) {
    }

    @Override
    public String toString() {
        return "RenderInput[eventId=" + eventId + ", type=" + type + ", phase=" + phase + ", transitEnd=" + transitEnd
                + ", subject=" + subject + ", companions=" + companions.size() + ", places=" + places.size()
                + ", tagOverride=" + (tagOverride != null) + ", profileVersion=" + profileVersion + "]";
    }

    public enum Phase { STARTED, ENDED }

    public enum TransitEnd { UNSPECIFIED, SETTLED, EXITED_FRAME }

    /**
     * 장면의 대상 하나.
     *
     * @param classId   COCO id (0 사람, 15 고양이, 16 개)
     * @param profileId 등록된 사람으로 풀렸으면 서버 프로필 id (삭제된 프로필이면 null)
     * @param name      등록 이름 (모르면 null)
     * @param localId   엣지가 보낸 사람 id (unknown-N 등). 사람이 아니거나 Re-ID 해석 전이면 null
     */
    public record Party(int classId, String profileId, String name, String localId) {

        @Override
        public String toString() {
            return "Party[classId=" + classId + ", kind=" + kind() + "]";   // 이름·id 는 출력하지 않는다
        }

        /** 렌더링 범주 — 주어 표현과 동반 묶음이 이것으로 갈린다. */
        Kind kind() {
            return switch (classId) {
                case KoreanSentenceRenderer.CLASS_PERSON -> name != null && !name.isBlank() ? Kind.NAMED
                        : localId != null ? Kind.UNREGISTERED : Kind.UNRESOLVED;
                case KoreanSentenceRenderer.CLASS_CAT -> Kind.CAT;
                case KoreanSentenceRenderer.CLASS_DOG -> Kind.DOG;
                default -> Kind.OTHER;
            };
        }
    }

    /** 순서가 곧 동반 나열 순서다(5절): 이름 있는 사람 → 등록되지 않은 사람 → 사람(미해석) → 고양이 → 강아지 → 그 외. */
    enum Kind { NAMED, UNREGISTERED, UNRESOLVED, CAT, DOG, OTHER }
}
