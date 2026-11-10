package com.spatialcam.server.grpc;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessException;

import com.spatialcam.server.storage.ObjectStorageException;

import java.sql.SQLException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import java.util.List;

/**
 * 저장소 예외가 "잠시 뒤 같은 요청을 다시 보내면 성공할 수 있는가" 를 판정한다.
 *
 * 엣지 재시도 분류의 서버 쪽 짝: true → UNAVAILABLE(엣지가 보관 후 재시도),
 * false → 이 분류기가 관여하지 않음(프레임워크 기본 상태 → 엣지 dead-letter 로 보관).
 *
 * Spring 의 Transient/NonTransient 계층을 그대로 쓰지 않는다.
 * DB 다운·커넥션 획득 실패({@link org.springframework.jdbc.CannotGetJdbcConnectionException})는
 * {@link DataAccessResourceFailureException} 인데, 이 클래스는 Spring 분류상
 * NonTransient DataAccessResourceException 의 하위다. "재시도해도 같은 결과" 라는 Spring 의 관점은
 * 한 요청 안에서의 재시도를 말하는 것이고, 엣지의 무기한 backoff 재시도 관점에서는 가장 대표적인 일시 장애다.
 *
 * 오브젝트 스토리지 실패({@link ObjectStorageException})는 정의상 일시 장애 — 이유는 그 클래스 주석.
 * 클립 수신기(StreamVideoClip)는 스트림 콜백 안에서 직접 onError 로 응답하므로 같은 분류를 직접 호출한다 → public.
 */
public final class StorageFailures {
    /**
     * 일시 장애로 보는 SQLState 접두어 (PostgreSQL Appendix A, SQL 표준 class 기준).
     * Spring 이 번역하지 못해 Uncategorized 로 감싼 경우를 위한 보조 판정.
     */
    private static final List<String> TRANSIENT_SQLSTATE_PREFIXES = List.of(
            "08",   // connection exception: 08001 연결 불가, 08006 연결 끊김 ...
            "53",   // insufficient resources: 53300 too_many_connections ...
            "57",   // operator intervention: 57P01 admin_shutdown, 57P03 cannot_connect_now, 57014 취소 ...
            "40");  // transaction rollback: 40001 serialization_failure, 40P01 deadlock

    /** cause 체인 순회 상한 */
    private static final int MAX_CAUSE_DEPTH = 16;

    private StorageFailures() {}

    public static boolean isTransient(Throwable failure) {
        Throwable c = failure;

        for(int depth = 0; c != null && depth < MAX_CAUSE_DEPTH; depth++, c = c.getCause()) {
            if(c instanceof ObjectStorageException) {             // S3 네트워크/타임아웃/5xx/설정 오류
                return true;
            }
            if(c instanceof TransientDataAccessException        // 락 타임아웃, 쿼리 타임아웃
                || c instanceof RecoverableDataAccessException  // 연결 재수립 후 성공 가능
                || c instanceof DataAccessResourceFailureException){ // DB 다운, 커넥션 획득 실패
                return true;
            }
            if(c instanceof SQLTransientException // Hikari 커넥션 대기 타임아웃 포함
                || c instanceof SQLRecoverableException){
                return true;
            }
            if(c instanceof SQLException sql && hasTransientState(sql.getSQLState())){
                return true;
            }
        }
        return false;
    }

    private static boolean hasTransientState(String sqlState) {
        if(sqlState == null){
            return false;
        }
        for(String prefix : TRANSIENT_SQLSTATE_PREFIXES){
            if(sqlState.startsWith(prefix)){
                return true;
            }
        }
        return false;
    }
}