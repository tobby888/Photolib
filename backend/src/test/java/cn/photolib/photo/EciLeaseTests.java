package cn.photolib.photo;

import cn.photolib.storage.StorageProperties;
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
    @Test
    void expirationFallsBackOnceAndRejectsLateResults(@TempDir Path directory) throws Exception {
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(Instant.EPOCH);
        var session = new EciSession(clock);
        session.start("test", 1);
        var processing = mock(PhotoProcessingService.class);
        var controller = new EciPhotoController(session, processing, mock(StorageProperties.class), clock);
        var photo = new PhotoProcessingService.RemotePhoto(1, "image/jpeg", directory,
                Files.write(directory.resolve("source.jpg"), new byte[]{1}));
        when(processing.claimRemote()).thenReturn(photo);
        var completion = new CompletableFuture<Void>();
        when(processing.finishRemote(photo, null)).thenReturn(completion);
        var response = new MockHttpServletResponse();
        controller.claim(response);
        UUID id = UUID.fromString(response.getHeader("X-Job-Id"));
        when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(301));
        controller.expire();
        controller.expire();
        var late = new MockHttpServletResponse();
        controller.result(id, new MockHttpServletRequest(), late);
        assertThat(late.getStatus()).isEqualTo(409);
        verify(processing).finishRemote(photo, null);
        assertThat(session.reserve()).isFalse();
        completion.complete(null);
        assertThat(session.reserve()).isTrue();
    }
}
