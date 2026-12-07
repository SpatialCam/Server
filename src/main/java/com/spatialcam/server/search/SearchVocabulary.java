package com.spatialcam.server.search;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * 검색 조건의 닫힌 어휘(검색 조건 필터 12-08, 결정 A — text-to-SQL 아님). 해석기(LLM·규칙)는 이 목록 안의 값만 고르고, 서버가 값을
 * 검증한 뒤 필터를 만든다. LLM 은 SQL·Qdrant 질의를 만들지 않는다 — 계정 카메라 범위는 언제나 서버가 AND 로 건다.
 *
 * <ul>
 *   <li>{@link EventKind}: 이벤트 종류 — REST 의 이름은 EventView.type 과 같은 문자열, 숫자는 proto EventType(Qdrant payload {@code type},
 *       events.type).</li>
 *   <li>{@link Subject}: 주체 — 엣지 판정 대상 COCO 클래스(Qdrant payload {@code class_id}, events.class_id).</li>
 *   <li>{@link Furniture}: 가구 기준 위치 — event_places(V14)의 COCO id, 한국어 이름은 렌더러({@link KoreanSentenceRenderer#PLACE_NAMES})와
 *       같은 표.</li>
 * </ul>
 */
public final class SearchVocabulary {

    private SearchVocabulary() {
    }

    /** 이벤트 종류. {@link #meaning} 은 LLM 지침에 그대로 들어간다(뜻 + 동의어). */
    public enum EventKind {
        LOITERING(1, "한자리에 머무름 - 머물다, 머무는, 머문, 앉아 있다, 오래 있다, 가만히 있다, 서성이다, 체류"),
        FALL(2, "넘어짐 - 넘어지다, 쓰러지다, 낙상, 자빠지다"),
        TRANSIT(3, "이동 - 지나가다, 나가다, 들어오다, 이동하다, 움직여 다른 곳으로 가다"),
        UNKNOWN_DETECTED(4, "처음 보는(등록되지 않은) 사람이 감지됨 - 낯선 사람, 모르는 사람이 query 의 전부일 때만");

        private final int code;
        private final String meaning;

        EventKind(int code, String meaning) {
            this.code = code;
            this.meaning = meaning;
        }

        /** proto EventType 숫자(events.type, Qdrant payload type). */
        public int code() {
            return code;
        }

        String meaning() {
            return meaning;
        }

        /** 의미 검색(Qdrant)에 색인되는 종류인가 — rag_design 4절: LOITERING·FALL·TRANSIT 만. */
        boolean indexed() {
            return this != UNKNOWN_DETECTED;
        }

        static Optional<EventKind> of(String name) {
            return Arrays.stream(values()).filter(k -> k.name().equals(name)).findFirst();
        }
    }

    /** 주체 — REST 이름은 소문자({@link #wire()}). */
    public enum Subject {
        PERSON("person", 0, "사람 - 반려동물과 구분해 사람만 찾을 때만"),
        CAT("cat", 15, "고양이 - 고양이, 냥이, 반려묘"),
        DOG("dog", 16, "강아지 - 강아지, 개, 멍멍이, 반려견");

        private final String wire;
        private final int classId;
        private final String meaning;

        Subject(String wire, int classId, String meaning) {
            this.wire = wire;
            this.classId = classId;
            this.meaning = meaning;
        }

        public String wire() {
            return wire;
        }

        /** COCO class id(events.class_id, Qdrant payload class_id). */
        public int classId() {
            return classId;
        }

        String meaning() {
            return meaning;
        }

        static Optional<Subject> of(String wire) {
            return Arrays.stream(values()).filter(s -> s.wire.equals(wire)).findFirst();
        }
    }

    /** 가구 기준 관계 — event_places.relation 숫자(proto PlaceRelation 1 ON, 2 IN_FRONT). null 은 관계 무관. */
    public enum Relation {
        ON(1), IN_FRONT(2);

        private final int code;

        Relation(int code) {
            this.code = code;
        }

        public int code() {
            return code;
        }

        static Optional<Relation> of(String name) {
            return Arrays.stream(values()).filter(r -> r.name().equals(name)).findFirst();
        }
    }

    /**
     * 가구 하나.
     *
     * @param classId COCO id (event_places.class_id)
     * @param key     LLM 구조화 출력의 값(영어 COCO 이름, 공백은 _)
     * @param words   규칙 해석의 낱말(앞부분 일치, 긴 것부터 본다)
     */
    public record Furniture(int classId, String key, List<String> words) {

        /** 화면 이름 — 렌더러 문장의 가구 이름과 같다. */
        public String name() {
            return KoreanSentenceRenderer.PLACE_NAMES.get(classId);
        }
    }

    /** 엣지 기본 PLACE_CLASSES(V14 주석)와 같은 11개. */
    public static final List<Furniture> FURNITURE = List.of(
            new Furniture(57, "couch", List.of("소파", "쇼파", "카우치")),
            new Furniture(59, "bed", List.of("침대")),
            new Furniture(56, "chair", List.of("의자")),
            new Furniture(13, "bench", List.of("벤치")),
            new Furniture(60, "dining_table", List.of("식탁", "테이블")),
            new Furniture(62, "tv", List.of("TV", "tv", "티비", "텔레비전", "텔레비젼", "티브이")),
            new Furniture(72, "refrigerator", List.of("냉장고")),
            new Furniture(69, "oven", List.of("오븐")),
            new Furniture(71, "sink", List.of("싱크대", "개수대")),
            new Furniture(61, "toilet", List.of("변기")),
            new Furniture(68, "microwave", List.of("전자레인지", "전자렌지")));

    static Optional<Furniture> furniture(int classId) {
        return FURNITURE.stream().filter(f -> f.classId() == classId).findFirst();
    }

    static Optional<Furniture> furnitureByKey(String key) {
        return FURNITURE.stream().filter(f -> f.key().equals(key)).findFirst();
    }
}
