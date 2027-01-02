package cn.photolib.photo;

import cn.photolib.common.error.BusinessException;
import cn.photolib.photo.mapper.EciScheduleMapper;
import cn.photolib.photo.mapper.PhotoMapper;
import cn.photolib.storage.EciWorkerArtifacts;
import cn.photolib.storage.StorageProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class EciScalerTests {
    private final Clock clock = mock(Clock.class);
    private final PhotoMapper photos = mock(PhotoMapper.class);
    private final EciCloud cloud = mock(EciCloud.class);
    private final EciSession session = new EciSession(clock);
    private final EciScheduleMapper schedule = mock(EciScheduleMapper.class);
    private final StorageProperties storage = mock(StorageProperties.class);
    private final EciPhotoController leases = mock(EciPhotoController.class);
    private final EciWorkerArtifacts.Downloads downloads = mock(EciWorkerArtifacts.Downloads.class);
    private final EciScaler scaler = new EciScaler(photos, cloud, session, clock, storage, schedule, leases);

    EciScalerTests() throws Exception {
        when(cloud.enabled()).thenReturn(true);
        at(0);
        when(storage.imageTargetBytes()).thenReturn(100L);
        when(photos.countEciPhotos(100)).thenReturn(11);
        when(cloud.prepare()).thenReturn(downloads);
        when(cloud.create(anyString(), anyString(), anyInt(), eq(downloads))).thenReturn("instance");
        scaler.load();
    }

    private void at(long seconds) {
        when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(seconds));
    }

    private MockHttpServletRequest worker() throws Exception {
        var token = ArgumentCaptor.forClass(String.class);
        verify(cloud).create(anyString(), token.capture(), anyInt(), eq(downloads));
        var request = new MockHttpServletRequest();
        request.setRemoteAddr("10.0.0.2");
        request.addHeader("Authorization", "Bearer " + token.getValue());
        assertThat(session.accepts(request)).isTrue();
        return request;
    }

    @ParameterizedTest
    @CsvSource({"11,1", "30,1", "31,2", "100,2", "101,4"})
    void sizesFromFreshCountAndWaitsOnlyForRemoteWork(int waiting, int workers) throws Exception {
        when(photos.countEciPhotos(100)).thenReturn(10, 101, waiting, 500, 3, 2, 2);
        scaler.tick();
        verify(cloud, never()).prepare();
        scaler.tick();
        scaler.tick();
        scaler.tick();
        verify(cloud).create(anyString(), anyString(), eq(workers), eq(downloads));
        var request = worker();
        long owner = session.reserve(request);
        assertThat(session.dispatch(owner)).isTrue();
        scaler.tick();
        assertThat(session.reserve(request)).isZero();
        assertThat(scaler.status().state()).isEqualTo("DRAINING");
        verify(cloud, never()).delete(anyString(), anyBoolean());
        session.finish(owner);
        scaler.tick();
        verify(cloud).delete("instance", false);
        assertThat(session.accepts(request)).isFalse();
    }

    @Test
    void cancelsIfBacklogDisappearsOrAdminPausesDuringPreparation() throws Exception {
        when(photos.countEciPhotos(100)).thenReturn(101, 0, 101);
        scaler.tick();
        when(cloud.prepare()).thenAnswer(call -> {
            assertThat(scaler.status().state()).isEqualTo("PREPARING");
            scaler.pause(true);
            return downloads;
        });
        scaler.tick();
        verify(cloud, times(2)).prepare();
        verify(cloud, never()).create(anyString(), anyString(), anyInt(), any());
        verify(schedule, never()).setPendingUntil(anyLong());
    }

    @Test
    void retriesFailedReleaseBeforeAnyQueueOrListLookup() throws Exception {
        when(photos.countEciPhotos(100)).thenReturn(11, 11, 0).thenThrow(new IllegalStateException());
        doThrow(new IllegalStateException()).doNothing().when(cloud).delete("instance", false);
        scaler.tick();
        var request = worker();
        at(60);
        when(cloud.list()).thenThrow(new IllegalStateException());
        scaler.tick();
        assertThat(session.accepts(request)).isFalse();
        assertThat(scaler.status().state()).isEqualTo("RELEASING");
        scaler.tick();
        verify(cloud).delete("instance", false);
        at(90);
        scaler.tick();
        verify(cloud, times(2)).delete("instance", false);
        verify(photos, times(3)).countEciPhotos(100);
        assertThat(scaler.status().instanceId()).isNull();
    }

    @Test
    void databaseOutageDrainsRatherThanKeepingAnIdleMachine() throws Exception {
        scaler.tick();
        when(photos.countEciPhotos(100)).thenThrow(new IllegalStateException());
        scaler.tick();
        verify(cloud).delete("instance", false);
    }

    @Test
    void noSuccessfulResultsTripsPersistentPauseEvenWithPolling() throws Exception {
        scaler.tick();
        var request = worker();
        at(298);
        assertThat(session.accepts(request)).isTrue();
        for (int seconds = 300; seconds <= 3600; seconds += 5) {
            at(seconds);
            scaler.tick();
        }
        verify(cloud).create(anyString(), anyString(), anyInt(), any());
        verify(cloud).delete("instance", false);
        verify(schedule).setPaused(true);
        assertThat(scaler.status().paused()).isTrue();
        assertThat(scaler.status().error()).contains("5 分钟");
        scaler.pause(false);
        scaler.tick();
        verify(cloud, times(2)).create(anyString(), anyString(), anyInt(), any());
    }

    @Test
    void ambiguousCreateBlocksNewRequestsEvenAfterRestartAndReapsLateGroup() throws Exception {
        when(cloud.create(anyString(), anyString(), anyInt(), any())).thenThrow(new IllegalStateException("secret"));
        scaler.tick();
        verify(schedule).setPendingUntil(3600000L);
        assertThat(scaler.status().error()).doesNotContain("secret");
        at(30);
        scaler.tick();
        assertThat(scaler.status().state()).isEqualTo("UNKNOWN");
        when(schedule.pendingUntil()).thenReturn(3600000L);
        var restarted = new EciScaler(photos, cloud, session, clock, storage, schedule, leases);
        restarted.load();
        restarted.tick();
        at(60);
        when(cloud.list()).thenReturn(List.of(new EciCloud.Instance("late", "Pending")));
        restarted.tick();
        verify(cloud).delete("late", false);
        verify(cloud).create(anyString(), anyString(), anyInt(), any());
    }

    @Test
    void forceReleaseTargetsOnlyTheDisplayedInstanceAndPreventsRecreation() throws Exception {
        scaler.tick();
        var request = worker();
        assertThat(session.dispatch(session.reserve(request))).isTrue();
        assertThatThrownBy(() -> scaler.forceRelease("previous")).isInstanceOf(BusinessException.class);
        assertThat(scaler.status().paused()).isFalse();
        var view = scaler.forceRelease("instance");
        assertThat(view.paused()).isTrue();
        assertThat(view.state()).isEqualTo("RELEASING");
        assertThat(session.accepts(request)).isFalse();
        verify(leases).abandon();
        scaler.tick();
        scaler.tick();
        verify(cloud).delete("instance", true);
        verify(cloud).create(anyString(), anyString(), anyInt(), any());
        assertThat(scaler.status().state()).isEqualTo("PAUSED");
    }

    @Test
    void restartedWhilePausedCleansOldGroupWithoutCreating() throws Exception {
        when(schedule.paused()).thenReturn(true);
        when(cloud.list()).thenReturn(List.of(new EciCloud.Instance("old", "Running")));
        scaler.load();
        scaler.tick();
        verify(cloud).delete("old", false);
        verify(cloud, never()).prepare();
    }

    @Test
    void oneHourLimitRetiresHealthyWorkerWithoutDisablingScheduling() throws Exception {
        scaler.tick();
        at(3580);
        var request = worker();
        long owner = session.reserve(request);
        assertThat(session.dispatch(owner)).isTrue();
        session.finish(owner);
        session.validated(owner);
        at(3600);
        scaler.tick();
        verify(cloud).delete("instance", false);
        assertThat(scaler.status().paused()).isFalse();
        assertThat(session.accepts(request)).isFalse();
    }

    @Test
    void listFailureAndFailureToPersistPauseCannotBlockKnownDeletion() throws Exception {
        scaler.tick();
        at(60);
        when(cloud.list()).thenThrow(new IllegalStateException());
        scaler.tick();
        at(300);
        doThrow(new IllegalStateException()).when(schedule).setPaused(true);
        scaler.tick();
        verify(cloud).delete("instance", false);
        assertThat(scaler.status().paused()).isTrue();
    }

    @Test
    void refusesToCreateWhileAnotherGroupIsBeingDeleted() throws Exception {
        when(cloud.list()).thenReturn(List.of(new EciCloud.Instance("previous", "Running")));
        scaler.tick();
        verify(cloud).delete("previous", false);
        verify(cloud, never()).prepare();
        verify(cloud, never()).create(anyString(), anyString(), anyInt(), any());
    }

    @Test
    void disabledNeverCallsCloudOrChangesPersistedPause() throws Exception {
        when(cloud.enabled()).thenReturn(false);
        scaler.tick();
        assertThat(scaler.status().state()).isEqualTo("DISABLED");
        assertThatThrownBy(() -> scaler.pause(false)).isInstanceOf(BusinessException.class);
        verify(cloud, never()).list();
        verify(schedule, never()).setPaused(anyBoolean());
    }
}
