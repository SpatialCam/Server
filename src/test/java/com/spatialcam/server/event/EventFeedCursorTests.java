package com.spatialcam.server.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import com.spatialcam.server.common.InvalidRequestException;

/** 피드 더 보기 커서(S5) 입력 규칙 — 복합/이전 계약/없음, beforeId 만·빈 값은 400. */
class EventFeedCursorTests {

    private static final Instant T = Instant.parse("2026-12-03T00:00:00Z");

    @Test
    void cursorShapes() {
        assertThat(EventFeedStore.Cursor.of(null, null)).isNull();
        assertThat(EventFeedStore.Cursor.of(T, null)).isEqualTo(new EventFeedStore.Cursor(T, null));
        assertThat(EventFeedStore.Cursor.of(T, "cam-1-1-2")).isEqualTo(new EventFeedStore.Cursor(T, "cam-1-1-2"));
    }

    @Test
    void beforeIdAloneOrBlankIsRejected() {
        assertThatThrownBy(() -> EventFeedStore.Cursor.of(null, "cam-1-1-2")).isInstanceOf(InvalidRequestException.class);
        assertThatThrownBy(() -> EventFeedStore.Cursor.of(T, "")).isInstanceOf(InvalidRequestException.class);
        assertThatThrownBy(() -> EventFeedStore.Cursor.of(T, "  ")).isInstanceOf(InvalidRequestException.class);
    }
}
