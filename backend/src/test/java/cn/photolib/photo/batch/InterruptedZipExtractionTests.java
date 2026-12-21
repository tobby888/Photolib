package cn.photolib.photo.batch;

import cn.photolib.common.upload.SafeImageZipExtractor;
import cn.photolib.photo.PhotoProcessingProperties;
import cn.photolib.photo.PhotoProcessingWorkspace;
import cn.photolib.storage.ObjectStorageService;
import cn.photolib.uploadlimit.UploadLimitService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@SpringBootTest
class InterruptedZipExtractionTests {
    private static final String ID = "zip-interrupted";

    @Test
    @Transactional
    void checksLiveBatchAndReferencesIncludingPathsOnOtherBatches(
            @Autowired JdbcClient jdbc, @Autowired PhotoUploadBatchMapper mapper,
            @Autowired SqlSessionTemplate sqlSession) {
        jdbc.sql("""
                INSERT INTO app_user (id, username, password_hash, display_name, role, enabled,
                                      must_change_password, version, deleted)
                VALUES (88742, 'zip-cleanup-user', 'hash', '上传者', 'MINISTER', TRUE, FALSE, 1, FALSE)
                """).update();
        jdbc.sql("""
                INSERT INTO photo_upload_batch (id, mode, created_by, status, archive_object_key, total_count)
                VALUES ('zip-interrupted', 'ZIP', 88742, 'PROCESSING', 'archive.zip', 0),
                       ('zip-committed', 'ZIP', 88742, 'PROCESSING', 'old.zip', 1)
                """).update();
        assertThat(mapper.countUnreferencedArchive(ID)).isOne();
        assertThat(mapper.countUnreferencedArchive("zip-committed")).isZero();
        jdbc.sql("""
                INSERT INTO photo_upload_item (batch_id, original_file_name, temp_object_key,
                    temp_local_path, content_type, size, status)
                VALUES ('zip-committed', 'a.jpg', 'temp/a.jpg', '/data/batches/zip-interrupted/a.jpg',
                        'image/jpeg', 100, 'WAITING_METADATA')
                """).update();
        // 测试用 JdbcClient 在一个事务里构造多个现场，它的写入不会自动清空 MyBatis 一级缓存。
        sqlSession.clearCache();
        assertThat(mapper.countUnreferencedArchive(ID)).isZero();
        jdbc.sql("UPDATE photo_upload_item SET temp_local_path=NULL WHERE batch_id='zip-committed'").update();
        sqlSession.clearCache();
        assertThat(mapper.countUnreferencedArchive(ID)).isOne();
        jdbc.sql("UPDATE photo_upload_item SET batch_id='zip-interrupted' WHERE batch_id='zip-committed'").update();
        sqlSession.clearCache();
        assertThat(mapper.countUnreferencedArchive(ID)).isZero();
    }

    @Test
    void checksReferencesOnlyForExistingRegularImageFiles(@TempDir Path temp) throws Exception {
        var workspace = workspace(temp);
        var checks = new AtomicInteger();
        assertThat(workspace.purgeInterruptedBatchFiles(ID, () -> checks.incrementAndGet() > 0)).isZero();
        assertThatThrownBy(() -> workspace.purgeInterruptedBatchFiles("../tasks", () -> true))
                .isInstanceOf(IllegalArgumentException.class);
        Path jpg = Files.createFile(workspace.createBatchFile(ID, ".jpg"));
        Path gif = Files.createFile(workspace.createBatchFile(ID, ".gif"));
        Path other = Files.createFile(workspace.createBatchFile("unrelated", ".png"));
        Path nested = Files.createDirectory(jpg.resolveSibling(UUID.randomUUID() + ".png"));
        Path note = Files.createFile(jpg.resolveSibling("unmanaged.jpg"));
        assertThat(workspace.purgeInterruptedBatchFiles(ID, () -> false)).isZero();
        assertThat(jpg).exists();
        assertThat(gif).exists();
        boolean secure;
        try (var entries = Files.newDirectoryStream(temp)) {
            secure = entries instanceof SecureDirectoryStream<?>;
        }
        assertThat(workspace.purgeInterruptedBatchFiles(ID, () -> checks.incrementAndGet() > 0))
                .isEqualTo(secure ? 2 : 0);
        assertThat(checks).hasValue(secure ? 1 : 0);
        assertThat(Files.exists(jpg)).isEqualTo(!secure);
        assertThat(Files.exists(gif)).isEqualTo(!secure);
        assertThat(other).exists();
        assertThat(nested).isDirectory();
        assertThat(note).exists();
    }

    @Test
    void neverFollowsDirectoryOrFileLinks(@TempDir Path temp) throws Exception {
        try (var opened = Files.newDirectoryStream(temp)) {
            assumeTrue(opened instanceof SecureDirectoryStream<?>);
        }
        var workspace = workspace(temp);
        Path outside = Files.createFile(temp.resolve(UUID.randomUUID() + ".jpg"));
        Path linkedDir = Files.createSymbolicLink(temp.resolve("batches").resolve(ID), temp);
        assertThat(workspace.purgeInterruptedBatchFiles(ID, () -> true)).isZero();
        assertThatThrownBy(() -> workspace.createBatchFile(ID, ".jpg")).isInstanceOf(IOException.class);
        assertThat(linkedDir).isSymbolicLink();
        Path link = Files.createSymbolicLink(workspace.createBatchFile("links", ".png"), outside);
        assertThat(workspace.purgeInterruptedBatchFiles("links", () -> true)).isZero();
        assertThat(link).isSymbolicLink();
        assertThat(outside).exists();
    }

    @Test
    void unknownCommitResultKeepsTheFilesThatMayAlreadyHaveBeenPublished(@TempDir Path temp)
            throws Exception {
        var mapper = mock(PhotoUploadBatchMapper.class);
        var storage = mock(ObjectStorageService.class);
        var extractor = mock(SafeImageZipExtractor.class);
        var workspace = workspace(temp);
        Path image = Files.createFile(workspace.createBatchFile(ID, ".jpg"));
        var batch = new PhotoUploadBatchEntity();
        batch.setId(ID);
        batch.setMode(BatchMode.ZIP);
        batch.setStatus(BatchStatus.PROCESSING);
        batch.setArchiveObjectKey("archive.zip");
        batch.setTotalCount(0);
        when(mapper.selectById(ID)).thenReturn(batch);
        when(storage.open("archive.zip")).thenReturn(new ByteArrayInputStream(new byte[0]));
        when(extractor.extractKeepingNames(any(), any(), any())).thenReturn(List.of(
                new SafeImageZipExtractor.ExtractedImage("a.jpg", image, "image/jpeg", 1, "a".repeat(64), null)));
        var transactions = mock(TransactionTemplate.class);
        doThrow(new IllegalStateException("commit result lost")).when(transactions).executeWithoutResult(any());
        // 重新标失败没有成功，模拟提交实际已生效、状态已不再是 PROCESSING。
        when(transactions.execute(org.mockito.ArgumentMatchers.<TransactionCallback<Boolean>>any())).thenReturn(false);
        var service = new BatchProcessingService(mapper, mock(PhotoUploadItemMapper.class),
                storage, workspace, extractor, transactions, mock(UploadLimitService.class));
        assertThatThrownBy(() -> service.processZip(ID)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("保留原文件");
        assertThat(image).isRegularFile();
        verify(storage, never()).delete(any());
    }

    @Test
    void simultaneousDirectCallsCannotCleanAnActiveExtraction() throws Exception {
        var mapper = mock(PhotoUploadBatchMapper.class);
        var workspace = mock(PhotoProcessingWorkspace.class);
        var service = new BatchProcessingService(mapper, mock(PhotoUploadItemMapper.class),
                mock(ObjectStorageService.class), workspace, mock(SafeImageZipExtractor.class),
                mock(TransactionTemplate.class), mock(UploadLimitService.class));
        var batch = new PhotoUploadBatchEntity();
        batch.setId(ID);
        batch.setMode(BatchMode.ZIP);
        batch.setStatus(BatchStatus.PROCESSING);
        batch.setArchiveObjectKey("archive.zip");
        batch.setTotalCount(0);
        when(mapper.selectById(ID)).thenReturn(batch).thenReturn(null);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(workspace.purgeInterruptedBatchFiles(eq(ID), any())).thenAnswer(invocation -> {
            entered.countDown();
            assertThat(release.await(5, TimeUnit.SECONDS)).isTrue();
            return 0;
        });
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> service.processZip(ID));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            var second = executor.submit(() -> service.processZip(ID));
            try {
                assertThatThrownBy(() -> second.get(100, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                verify(mapper).selectById(ID);
            } finally {
                release.countDown();
            }
            first.get(5, TimeUnit.SECONDS);
            second.get(5, TimeUnit.SECONDS);
            verify(workspace).purgeInterruptedBatchFiles(eq(ID), any());
        }
    }

    private static PhotoProcessingWorkspace workspace(Path temp) throws IOException {
        return new PhotoProcessingWorkspace(new PhotoProcessingProperties(1, temp.toRealPath().toString()));
    }
}
