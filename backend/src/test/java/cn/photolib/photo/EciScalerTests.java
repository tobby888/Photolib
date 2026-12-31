package cn.photolib.photo;

import cn.photolib.photo.mapper.PhotoMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.mock.web.MockHttpServletRequest;

import java.time.Clock;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class EciScalerTests {
    private final Clock clock = mock(Clock.class);
    private final PhotoMapper photos = mock(PhotoMapper.class);
    private final EciCloud cloud = mock(EciCloud.class);
    private final EciSession session = new EciSession(clock);
    private final EciScaler scaler = new EciScaler(photos, cloud, session, clock);

    EciScalerTests() throws Exception {
        when(cloud.enabled()).thenReturn(true);
        when(clock.instant()).thenReturn(Instant.EPOCH);
        when(cloud.create(anyString(), anyString(), anyInt())).thenReturn("instance");
    }

    @ParameterizedTest
    @CsvSource({"11,1", "30,1", "31,2", "100,2", "101,4"})
    void sizesOnceAtCreationAndDrainsBelowThree(int waiting, int workers) throws Exception {
        when(photos.countEciPhotos()).thenReturn(10, waiting, 500, 3, 2, 2);
        scaler.tick();
        verify(cloud, never()).create(anyString(), anyString(), anyInt());
        scaler.tick();
        scaler.tick();
        scaler.tick();
        verify(cloud).create(anyString(), anyString(), eq(workers));
        verify(cloud, times(1)).create(anyString(), anyString(), anyInt());
        assertThat(session.reserve()).isTrue();
        scaler.tick();
        assertThat(session.reserve()).isFalse();
        verify(cloud, never()).delete(anyString());
        session.release();
        scaler.tick();
        verify(cloud).delete("instance");
        assertThat(session.reserve()).isFalse();
    }

    @Test
    void retriesFailedReleaseAndRevokesTheOldIdentity() throws Exception {
        when(photos.countEciPhotos()).thenReturn(11, 2, 30);
        doThrow(new IllegalStateException()).doNothing().when(cloud).delete("instance");
        scaler.tick();
        scaler.tick();
        assertThat(session.reserve()).isFalse();
        scaler.tick();
        verify(cloud).delete("instance");
        when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(31));
        scaler.tick();
        verify(cloud, times(2)).delete("instance");
        verify(cloud).create(anyString(), anyString(), anyInt());
    }

    @Test
    void reconcilesUnknownOutcomesBeforeRetryAndReapsAnUnresponsiveWorker() throws Exception {
        when(photos.countEciPhotos()).thenReturn(11);
        when(cloud.list()).thenReturn(List.of(new EciCloud.Instance("previous", "Running")))
                .thenReturn(List.of(new EciCloud.Instance("late", "Pending")));
        when(cloud.create(anyString(), anyString(), anyInt()))
                .thenThrow(new IllegalStateException()).thenReturn("instance");
        scaler.tick();
        scaler.tick();
        verify(cloud).delete("previous");
        assertThat(session.reserve()).isFalse();
        when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(30));
        scaler.tick();
        verify(cloud).delete("late");
        when(cloud.list()).thenReturn(List.of(new EciCloud.Instance("instance", "Running"),
                new EciCloud.Instance("delayed", "Pending")));
        when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(90));
        scaler.tick();
        verify(cloud).delete("delayed");
        verify(cloud, never()).delete("instance");
        when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(331));
        scaler.tick();
        verify(cloud).delete("instance");
    }

    @Test
    void onlyCurrentTokenIsAcceptedAndRevocationIsImmediate() {
        var request = new MockHttpServletRequest();
        request.setRemoteAddr("10.0.0.2");
        request.addHeader("Authorization", "Bearer first");
        assertThat(session.accepts(request)).isFalse();
        session.start("first", 1);
        assertThat(session.accepts(request)).isTrue();
        assertThat(session.shouldStop(2)).isTrue();
        assertThat(session.accepts(request)).isFalse();
        session.start("next", 1);
        assertThat(session.accepts(request)).isFalse();
    }
}
