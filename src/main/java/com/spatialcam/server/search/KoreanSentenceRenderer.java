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
 *   <li>시간·장소·좌표·수치 임계는 넣지 않는다 — 시간은 필터가, 장소는 범위 밖(1절).</li>
 *   <li>사람 이름이 문장에 들어간다 → 문장·입력을 로그에 남기지 않는다(12절). 이 클래스는 로그를 쓰지 않는다.</li>
 *   <li>태그 수정본(6-3, SRS 2.3)이 생기면 템플릿 대신 그 문장을 쓴다 — 아직 테이블이 없어 입력에 없다.</li>
 * </ul>
 *
 * 문구를 바꾸면 {@link #RENDER_VERSION} 을 올린다 → 모든 이벤트의 hash 가 바뀌어 다시 임베딩된다.
 */
@Component
public class KoreanSentenceRenderer {

    /** 템플릿 버전. 문구·순서·조사 규칙을 바꾸면 올린다. */
    public static final String RENDER_VERSION = "ko-1";

    static final int CLASS_PERSON = 0;
    static final int CLASS_CAT = 15;
    static final int CLASS_DOG = 16;

    static final int TYPE_LOITERING = 1;
    static final int TYPE_FALL = 2;
    static final int TYPE_TRANSIT = 3;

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
        String subject = KoreanJosa.I_GA.attachTo(subjectWord(in.subject()));
        String predicate = switch (in.type()) {
            case TYPE_FALL -> "넘어졌다.";
            case TYPE_LOITERING -> loitering(in);
            case TYPE_TRANSIT -> switch (in.transitEnd() == null ? RenderInput.TransitEnd.UNSPECIFIED : in.transitEnd()) {
                case SETTLED -> "다른 곳으로 이동해 멈췄다.";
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
