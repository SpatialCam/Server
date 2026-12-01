package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;

import com.spatialcam.server.search.KoreanSentenceRenderer.Rendered;
import com.spatialcam.server.search.RenderInput.Party;
import com.spatialcam.server.search.RenderInput.Phase;
import com.spatialcam.server.search.RenderInput.TransitEnd;

/** 문장 규칙(rag_design 5절) — 순수 단위 테스트. 이름은 예시 이름. */
class KoreanSentenceRendererTests {

    private final KoreanSentenceRenderer renderer = new KoreanSentenceRenderer();

    private static final Party MOM = new Party(0, "p-mom", "엄마", "unknown-1");
    private static final Party DAD = new Party(0, "p-dad", "아빠", "unknown-2");
    private static final Party MINSU = new Party(0, "p-minsu", "민수", "unknown-3");
    private static final Party STRANGER = new Party(0, null, null, "unknown-9");
    private static final Party UNRESOLVED = new Party(0, null, null, null);
    private static final Party CAT = new Party(15, null, null, null);
    private static final Party DOG = new Party(16, null, null, null);

    // ---------------------------------------------------------------- 주어

    @Test
    void subjectWordFollowsTheParty() {
        assertThat(fall(MOM)).isEqualTo("엄마가 넘어졌다.");
        assertThat(fall(new Party(0, "p-1", "민준", "unknown-1"))).isEqualTo("민준이 넘어졌다.");
        assertThat(fall(new Party(0, "p-1", "Tom", "unknown-1"))).isEqualTo("Tom이(가) 넘어졌다.");
        assertThat(fall(STRANGER)).isEqualTo("등록되지 않은 사람이 넘어졌다.");
        assertThat(fall(UNRESOLVED)).isEqualTo("사람이 넘어졌다.");
        assertThat(fall(CAT)).isEqualTo("고양이가 넘어졌다.");
        assertThat(fall(DOG)).isEqualTo("강아지가 넘어졌다.");
        assertThat(fall(new Party(56, null, null, null))).isEqualTo("물체가 넘어졌다.");
    }

    @Test
    void blankNameIsTreatedAsNoNameAndNamesAreTidied() {
        assertThat(fall(new Party(0, "p-1", "  ", "unknown-1"))).isEqualTo("등록되지 않은 사람이 넘어졌다.");
        assertThat(fall(new Party(0, "p-1", " 큰\n 엄마 ", "unknown-1"))).isEqualTo("큰 엄마가 넘어졌다.");
    }

    // ---------------------------------------------------------------- 술어

    @Test
    void loiteringStartedAndLegacyUnspecified() {
        assertThat(sentence(loitering(MOM, Phase.STARTED, 12.0, false))).isEqualTo("엄마가 한자리에 머물렀다.");
        assertThat(sentence(loitering(MOM, null, null, false))).isEqualTo("엄마가 한자리에 머물렀다.");
    }

    @Test
    void loiteringEndedSaysHowLong() {
        assertThat(sentence(loitering(DAD, Phase.ENDED, 29.9, false))).isEqualTo("아빠가 잠깐 머문 뒤 자리를 떠났다.");
        assertThat(sentence(loitering(DAD, Phase.ENDED, 30.0, false))).isEqualTo("아빠가 한동안 머문 뒤 자리를 떠났다.");
        assertThat(sentence(loitering(DAD, Phase.ENDED, 299.9, false))).isEqualTo("아빠가 한동안 머문 뒤 자리를 떠났다.");
        assertThat(sentence(loitering(DAD, Phase.ENDED, 300.0, false))).isEqualTo("아빠가 오래 머문 뒤 자리를 떠났다.");
        assertThat(sentence(loitering(DAD, Phase.ENDED, null, false))).isEqualTo("아빠가 머문 뒤 자리를 떠났다.");
        assertThat(sentence(loitering(DAD, Phase.ENDED, Double.NaN, false))).isEqualTo("아빠가 머문 뒤 자리를 떠났다.");
    }

    @Test
    void observationCutIsNotLeaving() {
        assertThat(sentence(loitering(STRANGER, Phase.ENDED, 900.0, true)))
                .isEqualTo("등록되지 않은 사람이 카메라가 끊길 때까지 한자리에 머물러 있었다.");
    }

    @Test
    void transitEnds() {
        assertThat(sentence(transit(DOG, TransitEnd.SETTLED))).isEqualTo("강아지가 다른 곳으로 이동해 멈췄다.");
        assertThat(sentence(transit(UNRESOLVED, TransitEnd.EXITED_FRAME))).isEqualTo("사람이 이동해 화면 밖으로 나갔다.");
        assertThat(sentence(transit(MOM, TransitEnd.UNSPECIFIED))).isEqualTo("엄마가 다른 곳으로 이동했다.");
        assertThat(sentence(transit(MOM, null))).isEqualTo("엄마가 다른 곳으로 이동했다.");
    }

    @Test
    void nonIndexableTypeIsRejected() {
        assertThatThrownBy(() -> renderer.render(input(4, MOM, List.of())))
                .isInstanceOf(IllegalArgumentException.class).hasMessageNotContaining("엄마");
    }

    // ---------------------------------------------------------------- 동반

    @Test
    void companionsAreGroupedInAFixedOrder() {
        List<Party> scene = List.of(DOG, STRANGER, DAD, CAT, UNRESOLVED, DOG,
                MINSU, new Party(0, null, null, "unknown-10"));

        assertThat(sentence(input(2, MOM, scene)))
                .isEqualTo("엄마가 넘어졌다. 민수, 아빠, 등록되지 않은 사람 2명, 사람, 고양이, 강아지 2마리가 함께 있었다.");
    }

    @Test
    void singleCompanionsAndJosaOnTheLastWord() {
        assertThat(sentence(input(2, MOM, List.of(DOG)))).isEqualTo("엄마가 넘어졌다. 강아지가 함께 있었다.");
        assertThat(sentence(input(2, MOM, List.of(DOG, DOG)))).isEqualTo("엄마가 넘어졌다. 강아지 2마리가 함께 있었다.");
        assertThat(sentence(input(2, MOM, List.of(STRANGER, STRANGER, STRANGER))))
                .isEqualTo("엄마가 넘어졌다. 등록되지 않은 사람 3명이 함께 있었다.");
        assertThat(sentence(input(2, DOG, List.of(new Party(0, "p-1", "민준", "unknown-1")))))
                .isEqualTo("강아지가 넘어졌다. 민준이 함께 있었다.");
        assertThat(sentence(input(2, CAT, List.of(new Party(56, null, null, null), new Party(57, null, null, null)))))
                .isEqualTo("고양이가 넘어졌다. 물체 2개가 함께 있었다.");
    }

    @Test
    void samePersonIsListedOnceAndTheSubjectIsNotItsOwnCompanion() {
        Party momAgain = new Party(0, "p-mom", "엄마", "unknown-7");   // 같은 프로필이 다른 트랙으로 (엣지 쪽 중복)
        assertThat(sentence(input(2, MOM, List.of(momAgain, DAD, DAD)))).isEqualTo("엄마가 넘어졌다. 아빠가 함께 있었다.");
        assertThat(sentence(input(2, MOM, List.of(momAgain)))).isEqualTo("엄마가 넘어졌다.");
        // 이름이 같아도 다른 프로필이면 둘 다
        Party otherMinsu = new Party(0, "p-minsu-2", "민수", "unknown-8");
        assertThat(sentence(input(2, MOM, List.of(otherMinsu, MINSU)))).isEqualTo("엄마가 넘어졌다. 민수, 민수가 함께 있었다.");
    }

    @Test
    void noCompanionsAddsNothing() {
        assertThat(sentence(input(2, MOM, List.of()))).isEqualTo("엄마가 넘어졌다.");
    }

    // ---------------------------------------------------------------- 결정성 / hash

    @Test
    void sameSceneInAnyOrderGivesTheSameSentenceAndHash() {
        List<Party> scene = new ArrayList<>(List.of(DOG, STRANGER, DAD, CAT, UNRESOLVED, MINSU, DOG));
        Rendered first = renderer.render(input(2, MOM, scene));
        Random random = new Random(42);
        for (int i = 0; i < 20; i++) {
            Collections.shuffle(scene, random);
            Rendered again = renderer.render(input(2, MOM, scene));
            assertThat(again).isEqualTo(first);
        }
    }

    @Test
    void hashCoversTheRenderVersionAndTheSentence() throws Exception {
        Rendered r = renderer.render(input(2, MOM, List.of()));

        String expected = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
                (KoreanSentenceRenderer.RENDER_VERSION + "\n" + "엄마가 넘어졌다.").getBytes(StandardCharsets.UTF_8)));
        assertThat(r.hash()).isEqualTo(expected).hasSize(64).matches("[0-9a-f]+");
        assertThat(renderer.render(input(2, DAD, List.of())).hash()).isNotEqualTo(r.hash());
        assertThat(KoreanSentenceRenderer.hash("엄마가 넘어졌다.")).isEqualTo(r.hash());
    }

    // ---------------------------------------------------------------- 가구 기준 위치 (6-3 E)

    @Test
    void placesAddWhereTheSubjectWas() {
        assertThat(sentence(withPlaces(input(2, MOM, List.of()), place(57, 1)))).isEqualTo("엄마가 소파 위에서 넘어졌다.");
        assertThat(sentence(withPlaces(input(2, MOM, List.of()), place(62, 2)))).isEqualTo("엄마가 TV 앞에서 넘어졌다.");
        assertThat(sentence(withPlaces(loitering(MOM, Phase.STARTED, 60.0, false), place(59, 1))))
                .isEqualTo("엄마가 침대 위에서 한자리에 머물렀다.");
        assertThat(sentence(withPlaces(loitering(MOM, Phase.ENDED, 400.0, false), place(60, 2))))
                .isEqualTo("엄마가 식탁 앞에서 오래 머문 뒤 자리를 떠났다.");
    }

    @Test
    void aSettledTransitArrivesAtThePlaceAndOtherTransitsIgnoreIt() {
        assertThat(sentence(withPlaces(transit(MOM, TransitEnd.SETTLED), place(57, 2))))
                .isEqualTo("엄마가 소파 앞으로 이동해 멈췄다.");
        assertThat(sentence(withPlaces(transit(MOM, TransitEnd.SETTLED), place(59, 1))))
                .isEqualTo("엄마가 침대 위로 이동해 멈췄다.");
        assertThat(sentence(withPlaces(transit(MOM, TransitEnd.EXITED_FRAME), place(57, 1))))
                .isEqualTo("엄마가 이동해 화면 밖으로 나갔다.");
    }

    /** 아는 가구·관계의 첫 하나만 — 모르는 것은 건너뛰고, 둘째부터는 쓰지 않는다(중복도 문장에 안 나온다). */
    @Test
    void onlyTheFirstKnownPlaceIsUsed() {
        assertThat(sentence(withPlaces(input(2, MOM, List.of()), place(999, 1), place(57, 7), place(62, 2), place(57, 1))))
                .isEqualTo("엄마가 TV 앞에서 넘어졌다.");
        assertThat(sentence(withPlaces(input(2, MOM, List.of()), place(57, 1), place(57, 1))))
                .isEqualTo("엄마가 소파 위에서 넘어졌다.");
        assertThat(sentence(withPlaces(input(2, MOM, List.of()), place(999, 1)))).isEqualTo("엄마가 넘어졌다.");
    }

    /** E-2: 사람에게 "위" 는 앉거나 눕는 가구만 — 식탁·냉장고 ON 은 건너뛰고 다음 후보. 반려동물은 제한 없음. */
    @Test
    void peopleAreOnlyOnSeatsAndBedsWhilePetsCanBeOnAnything() {
        assertThat(sentence(withPlaces(input(2, MOM, List.of()), place(60, 1), place(62, 2))))
                .isEqualTo("엄마가 TV 앞에서 넘어졌다.");                                  // 식탁 위 → 건너뜀
        assertThat(sentence(withPlaces(input(2, MOM, List.of()), place(72, 1)))).isEqualTo("엄마가 넘어졌다.");
        assertThat(sentence(withPlaces(input(2, MOM, List.of()), place(61, 1)))).isEqualTo("엄마가 변기 위에서 넘어졌다.");
        assertThat(sentence(withPlaces(input(2, MOM, List.of()), place(60, 2)))).isEqualTo("엄마가 식탁 앞에서 넘어졌다.");
        Party cat = new Party(15, null, null, null);
        assertThat(sentence(withPlaces(input(2, cat, List.of()), place(60, 1)))).isEqualTo("고양이가 식탁 위에서 넘어졌다.");
    }

    @Test
    void aCutObservationKeepsThePlace() {
        assertThat(sentence(withPlaces(loitering(MOM, Phase.ENDED, 100.0, true), place(57, 1))))
                .isEqualTo("엄마가 소파 위에서 카메라가 끊길 때까지 한자리에 머물러 있었다.");
    }

    /** 동반 + 가구 위치도 결정적 — 동반 순서가 달라도 같은 hash. */
    @Test
    void companionsAndPlacesTogetherAreDeterministic() {
        Rendered a = renderer.render(withPlaces(input(2, MOM, List.of(DAD, new Party(16, null, null, null))), place(57, 1)));
        Rendered b = renderer.render(withPlaces(input(2, MOM, List.of(new Party(16, null, null, null), DAD)), place(57, 1)));
        assertThat(a).isEqualTo(b);
        assertThat(a.sentence()).isEqualTo("엄마가 소파 위에서 넘어졌다. 아빠, 강아지가 함께 있었다.");
    }

    /** 6-3 D: 수정본이 있으면 템플릿 대신 그 문장(가구·동반 무시), 빈 수정본은 무시. */
    @Test
    void aTagOverrideReplacesTheTemplate() {
        RenderInput in = withPlaces(input(2, MOM, List.of(DAD)), place(57, 1));
        RenderInput tagged = new RenderInput(in.eventId(), in.cameraId(), in.type(), in.phase(), in.dwellSec(),
                in.observationCut(), in.transitEnd(), in.subject(), in.companions(), in.profileVersion(), in.places(),
                " 할머니가 소파에서 미끄러졌다 ");
        assertThat(renderer.render(tagged)).isEqualTo(new Rendered("할머니가 소파에서 미끄러졌다",
                KoreanSentenceRenderer.hash("할머니가 소파에서 미끄러졌다")));
        RenderInput blank = new RenderInput(in.eventId(), in.cameraId(), in.type(), in.phase(), in.dwellSec(),
                in.observationCut(), in.transitEnd(), in.subject(), in.companions(), in.profileVersion(), in.places(), " ");
        assertThat(sentence(blank)).isEqualTo(sentence(in));
        assertThat(tagged.toString()).doesNotContain("할머니");
    }

    @Test
    void inputToStringNeverShowsNames() {
        RenderInput in = input(2, MOM, List.of(DAD));
        assertThat(in.toString()).doesNotContain("엄마", "아빠", "p-mom", "unknown-1");
    }

    // ---------------------------------------------------------------- helpers

    private String fall(Party subject) {
        return sentence(input(2, subject, List.of()));
    }

    private String sentence(RenderInput in) {
        return renderer.render(in).sentence();
    }

    private static RenderInput input(int type, Party subject, List<Party> companions) {
        return new RenderInput("e-1", "cam-1", type, null, null, false, null, subject, companions, 0);
    }

    private static RenderInput loitering(Party subject, Phase phase, Double dwell, boolean cut) {
        return new RenderInput("e-1", "cam-1", 1, phase, dwell, cut, null, subject, List.of(), 0);
    }

    private static RenderInput.Place place(int classId, int relation) {
        return new RenderInput.Place(classId, relation);
    }

    private static RenderInput withPlaces(RenderInput in, RenderInput.Place... places) {
        return new RenderInput(in.eventId(), in.cameraId(), in.type(), in.phase(), in.dwellSec(), in.observationCut(),
                in.transitEnd(), in.subject(), in.companions(), in.profileVersion(), List.of(places));
    }

    private static RenderInput transit(Party subject, TransitEnd end) {
        return new RenderInput("e-1", "cam-1", 3, null, null, false, end, subject, List.of(), 0);
    }
}
