package com.spatialcam.server.search;

import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import lombok.RequiredArgsConstructor;

/**
 * 지운 이벤트의 검색 벡터 정리 할 일(V23 deleted_events.vectors_purged_at). 이벤트를 지우면 색인 장부(event_index)는 FK cascade 로
 * 같이 사라져, "아직 Qdrant 포인트를 지우지 않은 이벤트" 를 아는 곳이 지운 기록뿐이다. {@link IndexingWorker} 가 자기 스레드에서
 * 처리한다 — 포인트를 쓰는 것도 그 스레드뿐이라 "쓰기와 지우기" 가 섞이지 않는다.
 */
@Repository
@RequiredArgsConstructor
public class DeletedVectorStore {

    public record Deleted(String cameraId, String eventId) {
    }

    private final JdbcClient jdbc;

    /** 벡터를 아직 지우지 않은 지운 이벤트(오래된 것부터). */
    public List<Deleted> pending(int limit) {
        return jdbc.sql("""
                        select camera_id, event_id from deleted_events
                        where vectors_purged_at is null order by deleted_at, event_id limit :limit
                        """)
                .param("limit", limit)
                .query((rs, n) -> new Deleted(rs.getString(1), rs.getString(2))).list();
    }

    /** 포인트를 지웠다. 그 사이 다시 "아직" 으로 돌아간 기록(삭제 보정)은 다음 사이클에 다시 잡힌다. */
    public void purged(Deleted d) {
        jdbc.sql("""
                        update deleted_events set vectors_purged_at = now()
                        where camera_id = :camera and event_id = :id and vectors_purged_at is null
                        """)
                .param("camera", d.cameraId()).param("id", d.eventId()).update();
    }
}
