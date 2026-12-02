package com.spatialcam.server.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

/**
 * {@link QueryInterpreter} 구현이 지켜야 할 계약(질의 해석 계획 4절) — 구현마다 이 클래스를 상속한 테스트를 하나 둔다(지금은 규칙,
 * 나중에 LLM). LLM 은 결정적이지 않으므로 계약은 "같은 값" 이 아니라 <b>불변식</b>({@link InterpretationValidator} V1–V6)이다.
 *
 * <ul>
 *   <li>코퍼스(규칙 파서 테스트의 대표 입력 + 평가 세트 eval/rag/queries.yaml + 경계)를 여러 기준 시각(월말·월초·월요일·윤년 앞)에서
 *       해석한 결과가 모두 검증을 통과한다.</li>
 *   <li>200자 이하 임의 문자열(시드 고정)에서 예외가 없다.</li>
 * </ul>
 */
abstract class QueryInterpreterContract {

    /** 등록 이름 — 평가 세트의 이름 + 대소문자·조사 경계용. */
    static final List<String> NAMES = List.of("엄마", "아빠", "민수", "민준", "Jisu", "지수", "엄마친구");

    static final List<Instant> REFERENCES = Stream.of(
                    "2026-11-25T21:00:00+09:00",   // 수요일 밤 (QueryParserTests 기준)
                    "2026-11-30T09:00:00+09:00",   // 월요일 — "이번 주말" 이 가장 먼 미래
                    "2026-12-01T00:30:00+09:00",   // 월초 자정 직후 — "이번 달" 의 끝이 가장 먼 미래
                    "2027-01-01T09:00:00+09:00",   // 해 바뀐 직후
                    "2028-02-28T12:00:00+09:00")   // 윤년 2월
            .map(s -> OffsetDateTime.parse(s).toInstant()).toList();

    static final List<String> CORPUS = List.of(
            "어제", "오늘", "어제 넘어진 사람", "오늘 넘어진 사람", "어제 저녁", "어제 밤", "어젯밤 1시", "어제 7시", "어제 저녁 넘어진 사람",
            "어제저녁 넘어진", "어제나간 사람", "어제랑 오늘 넘어진", "어제 그리고 오늘", "어제 또는 그제", "어제 아니면 오늘", "엊그저께 넘어진",
            "그제야 나간 사람", "최근 넘어진 사람", "요즘", "이번 주", "이번 주말", "이번 달", "주말", "지난주 넘어진", "지난 주말에 넘어진",
            "지난달", "지난 월요일", "월요일", "지난주 월요일 새벽에 나간 사람", "지난주 저녁 7시", "새벽", "자정", "한밤중", "오늘 밤 1시",
            "어제 밤 12시", "오전이나 오후", "오전 오후 저녁 밤", "아침이나 저녁", "오후 3시", "오후 ３시", "오전 13시", "오후 15시",
            "저녁 12시", "아침 12시", "아침식사 중", "저녁밥 먹다 넘어진", "2월 29일", "12/31", "12월 31일", "3월 1일", "999일 전",
            "3일 전", "이틀 전", "간밤색 옷", "어젯밤색 옷", "지난 밤색 옷", "시간밤", "민트색 옷", "ㄱㅏ방 든 사람", "ㅋㅋ 넘어진",
            "ㅎ어제 넘어진", "그리고는 나갔다", "넘어진 사람 및 쓰러진 사람", "이나", "어제 이나 넘어진 영상",
            "엄마 넘어진 사람", "엄마가 넘어짐", "엄마나 아빠가 넘어짐", "엄마한테도 간 강아지", "엄마친구 넘어짐", "엄마로 보이는 사람",
            "엄마였다", "아빠까지는 넘어짐", "아빠랑 민수한테 간 강아지", "민수처럼 누운 사람", "지수만 나온 장면", "JISU fell", "jisu fell",
            "엄​마 넘어짐", "어제 엄마가 넘어진 영상", "어제 저녁 아빠랑 엄마 그리고 아빠", "엄마", "?", "!!", "가".repeat(200),
            "어제 " + "넘".repeat(197));

    abstract QueryInterpreter interpreter();

    /**
     * 평가 세트(eval/rag/queries.yaml)의 질의. 상대 경로는 Gradle 테스트의 작업 디렉터리 = 프로젝트 루트를 가정한다 — 다른 곳에서
     * 실행하면 조용히 건너뛰지 않고 실패한다(코퍼스가 줄어든 채 통과하지 않게).
     */
    static List<String> evalQueries() throws IOException {
        Path file = Path.of("eval", "rag", "queries.yaml");
        assertThat(file).as("run from the project root (Gradle test working directory): %s", file.toAbsolutePath()).exists();
        List<String> out = new ArrayList<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String t = line.strip();
            if (t.startsWith("query:")) {
                out.add(t.substring("query:".length()).strip());
            }
        }
        return out;
    }

    @Test
    void everyInterpretationOfTheCorpusSatisfiesTheInvariants() throws IOException {
        List<String> queries = new ArrayList<>(CORPUS);
        List<String> eval = evalQueries();
        assertThat(eval).as("eval/rag/queries.yaml").isNotEmpty();
        queries.addAll(eval);
        InterpretationValidator validator = new InterpretationValidator();
        for (Instant reference : REFERENCES) {
            for (List<String> names : List.of(NAMES, List.<String>of())) {
                for (String q : queries) {
                    QueryContext ctx = new QueryContext(q, reference, names);
                    Interpretation result = interpreter().interpret(ctx);
                    InterpretationValidator.Result checked = validator.validate(ctx, result);
                    assertThat(checked.violations()).as("%s @ %s names=%d", q, reference, names.size()).isEmpty();
                    assertThat(checked.normalized()).as("already normalized: %s @ %s", q, reference)
                            .isEqualTo(result.parsed());
                }
            }
        }
    }

    @Test
    void randomShortStringsNeverThrow() {
        Random random = new Random(20261202L);
        String alphabet = "어제오늘밤새벽시분월일주말전후지난이번엄마아빠가는를랑하고이나 0123456789/:-?!.ㄱㅏ ​３ABCabc😀";
        int[] cps = alphabet.codePoints().toArray();
        for (int i = 0; i < 500; i++) {
            StringBuilder b = new StringBuilder();
            int len = 1 + random.nextInt(200);
            for (int j = 0; j < len; j++) {
                b.appendCodePoint(cps[random.nextInt(cps.length)]);
            }
            String q = b.toString();
            QueryContext ctx = new QueryContext(q, REFERENCES.get(i % REFERENCES.size()), NAMES);
            assertThatCode(() -> interpreter().interpret(ctx)).as("seed index %d", i).doesNotThrowAnyException();
        }
    }
}
