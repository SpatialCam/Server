package com.spatialcam.server.search;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.stereotype.Component;

import com.spatialcam.server.search.RenderInput.Kind;
import com.spatialcam.server.search.RenderInput.Party;

/**
 * 이벤트 → 한국어 문장 (rag_design 5절). 텍스트 벡터(text)의 입력이다. 엣지 태그(영어·클래스 번호·좌표)는 한국어 질의와
 * 맞지 않아서(프로토타입 C1 0% → 재구성 C2 72.6%) 서버가 정형 필드로 문장을 다시 만든다.
 *
 * <ul>
 *   <li><b>결정적</b>: 같은 입력 → 같은 문장. 동반 대상은 엣지 순서와 무관하게 정해진 순서로 나열한다.
 *       {@link #RENDER_VERSION} 과 함께 hash 해서 바뀐 것만 재임베딩한다(event_index.text_hash).</li>
 *   <li>시간·좌표·수치 임계는 넣지 않는다 — 시간은 필터가 맡는다. 장소는 <b>가구 기준 위치</b>만(6-3 E, 엣지 판정 — "소파 위에서",
 *       "TV 앞에서"): 엣지가 확실한 순으로 싣는 목록에서 아는 가구·관계의 <b>첫 하나</b>만 쓴다 — 둘을 나열하면 문장이 어색하고
 *       임베딩이 흐려진다. 모르는 가구·관계는 건너뛴다(같은 가구가 겹쳐 와도 첫 하나라 중복이 문장에 안 나온다).
 *       Loitering·Fall 은 주어 뒤 "{가구} {위|앞}에서", Transit 은 정착(SETTLED)일 때만 "{가구} {위로|앞으로} 이동해 멈췄다".</li>
 *   <li>사람 이름이 문장에 들어간다 → 문장·입력을 로그에 남기지 않는다(12절). 이 클래스는 로그를 쓰지 않는다.</li>
 *   <li>태그 수정본(6-3 D, SRS 2.3, event_tag_overrides)이 있으면 템플릿 대신 그 문장을 그대로 쓴다(교체 — 덧붙이면 템플릿의
 *       잘못된 서술이 남는다, 미결 4). RENDER_VERSION 은 그대로 — 수정본 문장이 hash 에 들어가 바뀐 것만 재임베딩된다.</li>
 * </ul>
 *
 * 문구를 바꾸면 {@link #RENDER_VERSION} 을 올린다 → 모든 이벤트의 hash 가 바뀌어 다시 임베딩된다.
 */
@Component
public class KoreanSentenceRenderer {

    /** 템플릿 버전. 문구·순서·조사 규칙을 바꾸면 올린다. */
    public static final String RENDER_VERSION = "ko-2";   // ko-2(6-3 E): 가구 기준 위치 수식어

    static final int CLASS_PERSON = 0;
    static final int CLASS_CAT = 15;
    static final int CLASS_DOG = 16;

    static final int TYPE_LOITERING = 1;
    static final int TYPE_FALL = 2;
    static final int TYPE_TRANSIT = 3;

    static final int RELATION_ON = 1;
    static final int RELATION_IN_FRONT = 2;

    /** 가구 COCO id → 한국어 이름 (엣지 기본 PLACE_CLASSES, Proto 36cc84f 주석). 없는 id 는 문장에 쓰지 않는다. */
    static final Map<Integer, String> PLACE_NAMES = Map.ofEntries(
            Map.entry(57, "소파"), Map.entry(59, "침대"), Map.entry(56, "의자"), Map.entry(13, "벤치"),
            Map.entry(60, "식탁"), Map.entry(62, "TV"), Map.entry(72, "냉장고"), Map.entry(69, "오븐"),
            Map.entry(71, "싱크대"), Map.entry(61, "변기"), Map.entry(68, "전자레인지"));

    /**
     * 사람이 "위에" 있을 수 있는 가구(앉거나 눕는 것) — 소파·의자·침대·벤치·변기. 엣지는 일반 ON 규칙으로 사람에게도 식탁·냉장고·
     * 오븐·싱크대 ON 을 낼 수 있다(식탁 뒤에 서서 아랫몸이 가려진 사람 — 엣지 확인 af10b8f). "엄마가 식탁 위에서 넘어졌다" 는
     * 틀린 문장이라 주체가 사람이면 이 밖의 ON 은 건너뛰고 다음 후보를 본다(서버 방어선 — 옛 엣지·PLACE_CLASSES 설정 대비).
     * 반려동물은 제한 없음(식탁·싱크대 위 고양이는 실제로 있다). IN_FRONT 는 모든 가구.
     */
    static final java.util.Set<Integer> PERSON_ON_PLACES = java.util.Set.of(57, 56, 59, 13, 61);

    /** 체류 길이 표현의 경계(초): 잠깐 < 30 s ≤ 한동안 < 5 min ≤ 오래. */
    static final double BRIEF_UNDER_SEC = 30;
    static final double WHILE_UNDER_SEC = 300;

    /** 이름 순서: 같은 이름이면 프로필 id 로 — 순서가 입력 순서에 좌우되지 않게. */
    private static final Comparator<Party> BY_NAME = Comparator.comparing((Party p) -> cleanName(p.name()))
            .thenComparing(p -> Objects.toString(p.profileId(), ""));

    /** 렌더링 결과. hash = sha256(RENDER_VERSION + "\n" + sentence), 소문자 hex. */
    public record Rendered(String sentence, String hash) {
    }

    /**
     * @throws IllegalArgumentException 인덱싱 대상이 아닌 종류(LOITERING / FALL / TRANSIT 외, 4절)
     */
    public Rendered render(RenderInput in) {
        if (in.type() != TYPE_LOITERING && in.type() != TYPE_FALL && in.type() != TYPE_TRANSIT) {
            throw new IllegalArgumentException("not an indexable event type: " + in.type());
        }
        if (in.tagOverride() != null && !in.tagOverride().isBlank()) {
            String sentence = in.tagOverride().strip();
            return new Rendered(sentence, hash(sentence));
        }
        String subject = KoreanJosa.I_GA.attachTo(subjectWord(in.subject()));
        RenderInput.Place place = place(in.places(), in.subject().classId() == CLASS_PERSON);
        String at = place == null ? "" : placeName(place) + (place.relation() == RELATION_ON ? " 위에서 " : " 앞에서 ");
        String predicate = switch (in.type()) {
            case TYPE_FALL -> at + "넘어졌다.";
            case TYPE_LOITERING -> at + loitering(in);
            case TYPE_TRANSIT -> switch (in.transitEnd() == null ? RenderInput.TransitEnd.UNSPECIFIED : in.transitEnd()) {
                case SETTLED -> place == null ? "다른 곳으로 이동해 멈췄다."
                        : placeName(place) + (place.relation() == RELATION_ON ? " 위로" : " 앞으로") + " 이동해 멈췄다.";
                case EXITED_FRAME -> "이동해 화면 밖으로 나갔다.";
                case UNSPECIFIED -> "다른 곳으로 이동했다.";
            };
            default -> throw new IllegalArgumentException("not an indexable event type: " + in.type());
        };
        String sentence = subject + " " + predicate;
        String companions = companions(in.subject(), in.companions());
        if (companions != null) {
            sentence += " " + companions;
        }
        return new Rendered(sentence, hash(sentence));
    }

    /** text_hash 값. 버전이 바뀌면 같은 문장도 다른 hash 가 된다(→ 재임베딩). */
    public static String hash(String sentence) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(
                    sha.digest((RENDER_VERSION + "\n" + sentence).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by every JVM", e);
        }
    }

    /**
     * 문장에 쓸 가구 위치: 아는 가구·아는 관계 중 첫 하나(엣지가 확실한 순으로 싣는다). 주체가 사람이면 ON 은
     * {@link #PERSON_ON_PLACES} 만. 없으면 null.
     */
    static RenderInput.Place place(List<RenderInput.Place> places, boolean person) {
        for (RenderInput.Place p : places) {
            if (!PLACE_NAMES.containsKey(p.classId())) {
                continue;
            }
            if (p.relation() == RELATION_IN_FRONT
                    || (p.relation() == RELATION_ON && (!person || PERSON_ON_PLACES.contains(p.classId())))) {
                return p;
            }
        }
        return null;
    }

    private static String placeName(RenderInput.Place p) {
        return PLACE_NAMES.get(p.classId());
    }

    private static String loitering(RenderInput in) {
        if (in.phase() != RenderInput.Phase.ENDED) {
            return "한자리에 머물렀다.";
        }
        if (in.observationCut()) {
            // "떠났다" 가 아니다 — "언제 나갔어?" 같은 질의에 떠남으로 잡히지 않게(엣지 태그와 같은 구분)
            return "카메라가 끊길 때까지 한자리에 머물러 있었다.";
        }
        return durationWord(in.dwellSec()) + "머문 뒤 자리를 떠났다.";
    }

    /** "잠깐 " / "한동안 " / "오래 " (뒤 공백 포함). 모르면 빈 문자열. */
    static String durationWord(Double dwellSec) {
        if (dwellSec == null || dwellSec.isNaN() || dwellSec < 0) {
            return "";
        }
        if (dwellSec < BRIEF_UNDER_SEC) {
            return "잠깐 ";
        }
        return dwellSec < WHILE_UNDER_SEC ? "한동안 " : "오래 ";
    }

    private static String subjectWord(Party p) {
        return switch (p.kind()) {
            case NAMED -> cleanName(p.name());
            case UNREGISTERED -> "등록되지 않은 사람";
            case UNRESOLVED -> "사람";
            case CAT -> "고양이";
            case DOG -> "강아지";
            case OTHER -> "물체";
        };
    }

    /**
     * "{동반} 함께 있었다." — 이름 있는 사람(이름순, 같은 사람은 한 번, 주체 본인 제외) → 등록되지 않은 사람 N명 →
     * 사람 N명(Re-ID 해석 전) → 고양이 N마리 → 강아지 N마리 → 물체 N개. 1이면 수를 붙이지 않는다. 조사는 마지막 말에.
     * 동반이 없으면 null.
     */
    private static String companions(Party subject, List<Party> companions) {
        List<Party> named = new ArrayList<>();
        Map<String, Party> seenProfiles = new LinkedHashMap<>();
        Map<Kind, Integer> counts = new EnumMap<>(Kind.class);
        for (Party c : companions) {
            Kind kind = c.kind();
            if (kind == Kind.NAMED) {
                String key = c.profileId() != null ? c.profileId() : "name:" + cleanName(c.name());
                boolean isSubject = c.profileId() != null && c.profileId().equals(subject.profileId());
                if (!isSubject && seenProfiles.putIfAbsent(key, c) == null) {
                    named.add(c);
                }
            } else {
                counts.merge(kind, 1, Integer::sum);
            }
        }
        named.sort(BY_NAME);

        List<String> parts = new ArrayList<>();
        named.forEach(p -> parts.add(cleanName(p.name())));
        addCount(parts, counts, Kind.UNREGISTERED, "등록되지 않은 사람", "명");
        addCount(parts, counts, Kind.UNRESOLVED, "사람", "명");
        addCount(parts, counts, Kind.CAT, "고양이", "마리");
        addCount(parts, counts, Kind.DOG, "강아지", "마리");
        addCount(parts, counts, Kind.OTHER, "물체", "개");
        if (parts.isEmpty()) {
            return null;
        }
        int last = parts.size() - 1;
        parts.set(last, KoreanJosa.I_GA.attachTo(parts.get(last)));
        return String.join(", ", parts) + " 함께 있었다.";
    }

    private static void addCount(List<String> parts, Map<Kind, Integer> counts, Kind kind, String word, String unit) {
        int n = counts.getOrDefault(kind, 0);
        if (n == 1) {
            parts.add(word);
        } else if (n > 1) {
            parts.add(word + " " + n + unit);
        }
    }

    /** 이름의 앞뒤 공백을 지우고 안쪽 공백·제어 문자 묶음을 공백 하나로 — 문장 구조가 이름 때문에 깨지지 않게. */
    static String cleanName(String name) {
        return name == null ? "" : name.strip().replaceAll("[\\s\\p{Cntrl}]+", " ");
    }
}
