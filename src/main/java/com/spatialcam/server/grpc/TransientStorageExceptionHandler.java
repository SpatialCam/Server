package com.spatialcam.server.grpc;

import io.grpc.Status;
import io.grpc.StatusException;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.grpc.server.exception.GrpcExceptionHandler;
import org.springframework.stereotype.Component;

/**
 * 저장소 일시 장애 → {@code UNAVAILABLE}.
 * <p>
 * gRPC 서비스 메서드에서 던져진 예외는 Spring gRPC 의 예외 인터셉터가 모든
 * {@link GrpcExceptionHandler} 빈에 넘긴다. 처리 안 하면 기본 상태(UNKNOWN 계열)가 나가고,
 * 엣지는 이를 영구 실패로 분류해 dead-letter 로 옮긴다 — DB 가 잠깐 죽은 동안 들어온
 * 정상 이벤트가 전부 dead-letter 에 쌓이는 셈. 이 핸들러가 그걸 막는다.
 * <p>
 * 모든 서비스(SendMetadata, 이후 StreamVideoClip / GetProfileChanges)에 공통 적용되도록
 * 서비스 안 try/catch 가 아니라 전역 핸들러로 둔다.
 * <p>
 * 분류할 수 없는 예외(서버 버그 등)는 {@code null} → 프레임워크 기본 처리.
 * 엣지는 그 이벤트를 dead-letter 에 보관하고 다음 이벤트로 진행한다(버리지 않음).
 * 결정적 버그를 UNAVAILABLE 로 내면 그 이벤트가 엣지 큐 맨 앞에서 영원히 재시도되며
 * 뒤 이벤트 전체를 막는다(head-of-line blocking) — 그래서 "모르면 일시 장애" 로 두지 않는다.
 */
@Slf4j
@Component
public class TransientStorageExceptionHandler implements GrpcExceptionHandler {
    @Override
    public @Nullable StatusException handleException(Throwable exception) {
        if (!StorageFailures.isTransient(exception)) {
            return null;
        }
        log.warn("storage temporarily unavailable -> UNAVAILABLE ({}: {})",
                exception.getClass().getSimpleName(), exception.getMessage());
        return Status.UNAVAILABLE
                .withDescription("storage temporarily unavailable")
                .withCause(exception)          // 서버 로그용. cause 는 wire 로 나가지 않는다
                .asException();
    }
}
