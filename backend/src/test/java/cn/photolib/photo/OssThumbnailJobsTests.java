package cn.photolib.photo;

import cn.photolib.photo.mapper.PhotoMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OssThumbnailJobsTests {
    private static final String TYPE = "image/jpeg";
    private static final String FINISHED = "photos/finished.jpg";
    private final OssAvifPreview encoder = mock(OssAvifPreview.class);
    private final PhotoMapper photos = mock(PhotoMapper.class);
    private final PreviewProfilePolicy profiles = mock(PreviewProfilePolicy.class);
    private final TransactionTemplate transactions = mock(TransactionTemplate.class);
    private final PreviewProfilePolicy.CommitPermit permit =
            new PreviewProfilePolicy.CommitPermit(PreviewProfile.ossAvif(), false, null);
    private final OssThumbnailJobs.Source finished = new OssThumbnailJobs.Source(FINISHED, TYPE, 12);
    private final OssThumbnailJobs jobs = new OssThumbnailJobs(encoder, photos, profiles, transactions);

    @BeforeEach
    void start() {
        when(profiles.lockAndValidateForCommit(permit)).thenReturn(true);
        when(transactions.execute(any())).thenAnswer(call ->
                call.getArgument(0, TransactionCallback.class).doInTransaction(mock(TransactionStatus.class)));
    }

    @AfterEach
    void stop() {
        jobs.stop();
    }

    @Test
    void convertsTheFinishedObjectOnAVirtualThreadAndWaitsForCommitBeforeAttaching() throws Exception {
        var worker = new CompletableFuture<Thread>();
        when(encoder.generate(eq(42L), eq(FINISHED), eq(TYPE), eq(12L), anyString()))
                .thenAnswer(call -> {
                    worker.complete(Thread.currentThread());
                    return new OssAvifPreview.Thumbnail(call.getArgument(4), 731);
                });
        when(photos.attachCloudThumbnail(eq(42L), eq(FINISHED), anyString(), eq(731L), any()))
                .thenReturn(1);

        var pending = jobs.beginFromStored(42, finished, permit);
        assertThat(worker.get(5, TimeUnit.SECONDS).isVirtual()).isTrue();
        verifyNoInteractions(photos);
        pending.publish(finished);
        pending.discard(); // The caller's finally block cannot undo a committed result.

        verify(photos, timeout(5000)).attachCloudThumbnail(
                eq(42L), eq(FINISHED), endsWith(".avif"), eq(731L), any());
        verify(encoder, never()).delete(anyString());
    }

    @Test
    void doesNotRetryAnUnusableFinishedObjectAgainstTheSameKey() throws Exception {
        var worker = new CompletableFuture<Thread>();
        when(encoder.generate(eq(42L), eq(FINISHED), eq(TYPE), eq(12L), anyString()))
                .thenAnswer(call -> {
                    worker.complete(Thread.currentThread());
                    throw new OssAvifPreview.UnusableImage("unsupported");
                });
        jobs.beginFromStored(42, finished, permit).publish(finished);

        assertThat(worker.get(5, TimeUnit.SECONDS).join(Duration.ofSeconds(5))).isTrue();
        verify(encoder).generate(eq(42L), eq(FINISHED), eq(TYPE), eq(12L), anyString());
        verifyNoMoreInteractions(encoder);
        verifyNoInteractions(photos);
    }

    @Test
    void zipUsesTheVerifiedOriginalWithoutRestagingOrDeletingIt() throws Exception {
        var original = new OssThumbnailJobs.Source("temporary/batches/zip/1.jpg", TYPE, 10);
        when(encoder.generate(eq(42L), eq(original.key()), eq(TYPE), eq(10L), anyString()))
                .thenAnswer(call -> new OssAvifPreview.Thumbnail(call.getArgument(4), 731));
        when(photos.attachCloudThumbnail(eq(42L), eq(FINISHED), anyString(), eq(731L), any()))
                .thenReturn(1);
        var pending = jobs.beginFromStored(42, original, permit);
        verify(encoder, timeout(5000)).generate(eq(42L), eq(original.key()), eq(TYPE), eq(10L), anyString());
        verifyNoInteractions(photos);
        pending.publish(new OssThumbnailJobs.Source(FINISHED, TYPE, 5));
        verify(photos, timeout(5000)).attachCloudThumbnail(eq(42L), eq(FINISHED), anyString(), eq(731L), any());
        verify(encoder, never()).delete(original.key());
    }

    @Test
    void unusableZipOriginalFallsBackToTheCommittedFinishedKey() throws Exception {
        var original = new OssThumbnailJobs.Source("temporary/batches/zip/1.jpg", TYPE, 10);
        when(encoder.generate(eq(42L), eq(original.key()), eq(TYPE), eq(10L), anyString()))
                .thenThrow(new OssAvifPreview.UnusableImage("unsupported"));
        when(encoder.generate(eq(42L), eq(FINISHED), eq(TYPE), eq(5L), anyString()))
                .thenAnswer(call -> new OssAvifPreview.Thumbnail(call.getArgument(4), 731));
        when(photos.attachCloudThumbnail(eq(42L), eq(FINISHED), anyString(), eq(731L), any()))
                .thenReturn(1);
        jobs.beginFromStored(42, original, permit).publish(new OssThumbnailJobs.Source(FINISHED, TYPE, 5));
        verify(photos, timeout(5000)).attachCloudThumbnail(eq(42L), eq(FINISHED), anyString(), eq(731L), any());
        verify(encoder, never()).delete(original.key());
    }

    @Test
    void oversizedZipOriginalUsesTheFinishedObject() throws Exception {
        var original = new OssThumbnailJobs.Source("temporary/batches/zip/2.jpg", TYPE,
                OssAvifPreview.MAX_SOURCE_BYTES + 1);
        when(encoder.generate(eq(42L), eq(FINISHED), eq(TYPE), eq(12L), anyString()))
                .thenAnswer(call -> new OssAvifPreview.Thumbnail(call.getArgument(4), 731));
        when(photos.attachCloudThumbnail(eq(42L), eq(FINISHED), anyString(), eq(731L), any()))
                .thenReturn(1);
        var pending = jobs.beginFromStored(42, original, permit);
        verifyNoInteractions(encoder, photos);
        pending.publish(finished);

        verify(photos, timeout(5000)).attachCloudThumbnail(
                eq(42L), eq(FINISHED), endsWith(".avif"), eq(731L), any());
        verify(encoder, never()).generate(anyLong(), eq(original.key()), anyString(), anyLong(), anyString());
    }

    @Test
    void discardsOnlyThePersistedPreviewWhenPublicationFails() throws Exception {
        when(encoder.generate(eq(42L), eq(FINISHED), eq(TYPE), eq(12L), anyString()))
                .thenAnswer(call -> new OssAvifPreview.Thumbnail(call.getArgument(4), 731));

        jobs.beginFromStored(42, finished, permit).discard();

        verify(encoder, timeout(5000)).delete(endsWith(".avif"));
        verify(encoder, never()).delete(FINISHED);
        verifyNoInteractions(photos);
    }

    @Test
    void removesOutputWhenThePhotoWasReplacedOrAnotherJobAlreadyAttachedItsThumbnail() throws Exception {
        when(encoder.generate(eq(42L), eq(FINISHED), eq(TYPE), eq(12L), anyString()))
                .thenAnswer(call -> new OssAvifPreview.Thumbnail(call.getArgument(4), 731));
        jobs.beginFromStored(42, finished, permit).publish(finished);

        verify(encoder, timeout(5000)).delete(endsWith(".avif"));
        verify(photos).attachCloudThumbnail(eq(42L), eq(FINISHED), anyString(), eq(731L), any());
    }

    @Test
    void refusesToAttachOutputUnderAChangedProfile() throws Exception {
        when(profiles.lockAndValidateForCommit(permit)).thenReturn(false);
        when(encoder.generate(eq(42L), eq(FINISHED), eq(TYPE), eq(12L), anyString()))
                .thenAnswer(call -> new OssAvifPreview.Thumbnail(call.getArgument(4), 731));
        jobs.beginFromStored(42, finished, permit).publish(finished);

        verify(encoder, timeout(5000)).delete(endsWith(".avif"));
        verifyNoInteractions(photos);
    }

}
