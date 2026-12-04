package com.spatialcam.server.profile;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import com.spatialcam.server.event.EventTagService;
import com.spatialcam.server.storage.ObjectStorage;
import com.spatialcam.server.storage.ObjectStorageException;

/** 얼굴 사진 링크 서명이 실패해도(AWS 역할 자격 증명 없음) 프로필 목록은 그대로 — 링크만 null. */
class ProfileLinkTests {

    @Test
    void aLinkSigningFailureBlanksOnlyTheSnapshotLink() {
        Instant at = Instant.parse("2026-11-24T10:00:00Z");
        ProfileStore store = mock(ProfileStore.class);
        when(store.listProfiles(7L)).thenReturn(List.of(
                new Profile("p-1", "cam-1", "엄마", "snap/p-1.jpg", 3, List.of("unknown-3"), at, at, null, null),
                new Profile("p-2", "cam-1", "아빠", null, 1, List.of(), at, at, null, null)));
        ObjectStorage storage = mock(ObjectStorage.class);
        when(storage.downloadUrl(any())).thenThrow(new ObjectStorageException("presign failed", new RuntimeException()));
        ProfileService service = new ProfileService(store, storage, mock(ApplicationEventPublisher.class),
                mock(DetectionEraser.class), mock(EventTagService.class));

        List<ProfileResult> profiles = service.list(7L);

        assertThat(profiles).extracting(ProfileResult::profileId).containsExactly("p-1", "p-2");
        assertThat(profiles).extracting(ProfileResult::snapshotUrl).containsOnlyNulls();
        assertThat(profiles.get(0).name()).isEqualTo("엄마");
        assertThat(profiles.get(0).localIds()).containsExactly("unknown-3");
    }
}
