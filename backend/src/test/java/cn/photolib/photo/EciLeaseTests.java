package cn.photolib.photo;

import cn.photolib.storage.StorageProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class EciLeaseTests {
    private final Clock clock = mock(Clock.class);
    private final EciSession session = new EciSession(clock);
    private final PhotoProcessingService processing = mock(PhotoProcessingService.class);
    private final StorageProperties storage = mock(StorageProperties.class);
    private final EciPhotoController controller = new EciPhotoController(session, processing, storage, clock);
    private final CompletableFuture<Void> local = new CompletableFuture<>();
    private PhotoProcessingService.RemotePhoto photo;

    @BeforeEach
    void setup(@TempDir Path directory) throws Exception {
        when(clock.instant()).thenReturn(Instant.EPOCH);
        session.start("test", 1);
        photo = new PhotoProcessingService.RemotePhoto(1, "image/jpeg", directory,
                Files.write(directory.resolve("source.jpg"), new byte[]{1}));
        when(storage.imageTargetBytes()).thenReturn(10L);
        when(processing.claimRemote()).thenReturn(photo);
        when(processing.finishRemote(eq(photo), nullable(PhotoProcessingService.RemoteResult.class))).thenReturn(local);
    }

    private MockHttpServletRequest request(String token) {
        var request = new MockHttpServletRequest();
        request.setRemoteAddr("10.0.0.1");
        request.addHeader("Authorization", "Bearer " + token);
        assertThat(session.accepts(request)).isTrue();
        return request;
    }

    private UUID claim() throws Exception {
        var response = new MockHttpServletResponse();
        controller.claim(request("test"), response);
        return UUID.fromString(response.getHeader("X-Job-Id"));
    }

    @Test
    void expirationFallsBackOnceAndRejectsLateResults() throws Exception {
        UUID id = claim();
        when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(300));
        controller.expire();
        controller.expire();
        var late = new MockHttpServletResponse();
        controller.result(id, request("test"), late);
        assertThat(late.getStatus()).isEqualTo(409);
        verify(processing).finishRemote(photo, null);
        assertThat(session.lastResult()).isNull();
        assertThat(session.inFlight()).isZero();
        assertThat(session.reserve(request("test"))).isZero();
        local.complete(null);
        assertThat(session.reserve(request("test"))).isPositive();
    }

    @Test
    void drainStopsAfterResultWithoutWaitingForLocalProcessing() throws Exception {
        UUID id = claim();
        assertThat(session.shouldStop(0)).isFalse();
        assertThat(session.draining()).isTrue();
        when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(5));
        var request = request("test");
        request.setContent(new byte[]{1});
        var response = new MockHttpServletResponse();
        controller.result(id, request, response);
        assertThat(response.getStatus()).isEqualTo(204);
        verify(processing).finishRemote(eq(photo), notNull());
        assertThat(session.lastResult()).isNull();
        assertThat(session.inFlight()).isZero();
        assertThat(session.shouldStop(0)).isTrue();
        assertThat(local).isNotDone();
    }

    @Test
    void rejectedResultDoesNotCountAsProgress() throws Exception {
        UUID id = claim();
        var request = request("test");
        request.setContent(new byte[11]);
        var response = new MockHttpServletResponse();
        controller.result(id, request, response);
        assertThat(response.getStatus()).isEqualTo(413);
        verify(processing).finishRemote(photo, null);
        assertThat(session.lastResult()).isNull();
        assertThat(session.shouldStop(0)).isTrue();
    }

    @Test
    void disconnectedWorkerFallsBackOnceAndLateCallbackCannotAffectNextWorker() throws Exception {
        UUID id = claim();
        var stale = request("test");
        when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(300));
        assertThat(session.shouldStop(20)).isTrue();
        controller.abandon();
        controller.abandon();
        controller.expire();
        verify(processing).finishRemote(photo, null);
        session.start("next", 1);
        assertThat(session.contacted()).isFalse();
        var next = new MockHttpServletResponse();
        controller.claim(request("next"), next);
        local.complete(null);
        assertThat(session.reserve(stale)).isZero();
        assertThat(session.reserve(request("next"))).isZero();
        var late = new MockHttpServletResponse();
        controller.result(id, stale, late);
        assertThat(late.getStatus()).isEqualTo(409);
        controller.fail(UUID.fromString(next.getHeader("X-Job-Id")), stale, late);
        assertThat(late.getStatus()).isEqualTo(409);
        controller.abandon();
        assertThat(session.inFlight()).isOne();
        assertThat(session.lastResult()).isNull();
        verify(processing).finishRemote(photo, null);
    }

    @Test
    void pauseDuringSourcePreparationCannotPublishAnOldLease() throws Exception {
        when(processing.claimRemote()).thenAnswer(call -> {
            assertThat(session.shouldStop(0)).isTrue();
            controller.abandon();
            session.start("next", 1);
            return photo;
        });
        var stale = request("test");
        var response = new MockHttpServletResponse();
        controller.claim(stale, response);
        assertThat(response.getStatus()).isEqualTo(204);
        assertThat(response.getHeader("X-Job-Id")).isNull();
        verify(processing).finishRemote(photo, null);
        assertThat(session.inFlight()).isZero();
        assertThat(session.reserve(stale)).isZero();
        assertThat(session.reserve(request("next"))).isPositive();
        local.complete(null);
        assertThat(session.reserve(request("next"))).isZero();
    }
}
