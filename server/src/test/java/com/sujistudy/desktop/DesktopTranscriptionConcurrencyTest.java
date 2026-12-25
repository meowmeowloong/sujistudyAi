package com.sujistudy.desktop;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sujistudy.asr.AsrProvider;
import com.sujistudy.asr.AsrSegment;
import com.sujistudy.entity.Material;
import com.sujistudy.mapper.MaterialMapper;
import com.sujistudy.rag.EmbeddingClient;
import com.sujistudy.service.MaterialService;
import com.sujistudy.service.VideoTranscriptionService;
import com.sujistudy.storage.LocalStorageProvider;
import com.sujistudy.storage.StorageProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("desktop")
@Import(DesktopTranscriptionConcurrencyTest.SlowAsrConfig.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DesktopTranscriptionConcurrencyTest {

    @TempDir
    static Path tempDir;

    @DynamicPropertySource
    static void desktopProperties(DynamicPropertyRegistry registry) {
        Path dataDir = tempDir.resolve("data");
        try {
            Files.createDirectories(dataDir);
        } catch (IOException exception) {
            throw new UncheckedIOException(exception);
        }
        registry.add("SUJISTUDY_DESKTOP_DATA_DIR", () -> dataDir.toString());
        registry.add("SUJISTUDY_DESKTOP_DB_PATH", () -> dataDir.resolve("sujistudy.db").toString());
        registry.add("SUJISTUDY_MAGPIE_BASE_URL", () -> "");
        registry.add("SUJISTUDY_MAGPIE_API_KEY", () -> "");
        registry.add("SUJISTUDY_MAGPIE_CHAT_MODEL", () -> "");
        registry.add("SUJISTUDY_EMBEDDING_MODEL", () -> "");
        registry.add("SUJISTUDY_RAG_ENABLED", () -> "true");
    }

    @Autowired
    private MaterialService materialService;

    @Autowired
    private MaterialMapper materialMapper;

    @Autowired
    private StorageProvider storageProvider;

    @Autowired
    private VideoTranscriptionService transcriptionService;

    @Autowired
    private SlowAsrProvider slowAsrProvider;

    @MockBean
    private EmbeddingClient embeddingClient;

    @BeforeEach
    void resetAsr() {
        slowAsrProvider.reset();
    }

    @AfterEach
    void releaseAsr() {
        slowAsrProvider.release();
    }

    @Test
    void deletingMaterialDuringLongAsrDoesNotBlockOnDatabasePool() throws Exception {
        Path video = tempDir.resolve("lesson.mp4");
        Files.write(video, new byte[]{1, 2, 3});
        Material material = materialService.create("VIDEO", "并发转写回归", 1L);
        String objectKey = "materials/" + material.getId() + "/local-test.mp4";
        ((LocalStorageProvider) storageProvider).registerLocalFile(objectKey, video);
        materialMapper.update(null, Wrappers.<Material>lambdaUpdate()
                .eq(Material::getId, material.getId())
                .set(Material::getObjectKey, objectKey)
                .set(Material::getStatus, "PROCESSING"));

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<?> transcription = executor.submit(() -> transcriptionService.transcribe(material.getId()));
            assertThat(slowAsrProvider.started.await(5, TimeUnit.SECONDS)).isTrue();

            long startedAt = System.nanoTime();
            materialService.delete(material.getId(), 1L);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
            assertThat(elapsedMs).isLessThan(5000L);

            slowAsrProvider.release();
            transcription.get(5, TimeUnit.SECONDS);
        } finally {
            slowAsrProvider.release();
            executor.shutdownNow();
        }

        assertThat(materialService.findById(material.getId())).isEmpty();
    }

    @TestConfiguration
    static class SlowAsrConfig {
        @Bean
        @Primary
        SlowAsrProvider slowAsrProvider() {
            return new SlowAsrProvider();
        }
    }

    static class SlowAsrProvider implements AsrProvider {
        private CountDownLatch started = new CountDownLatch(1);
        private CountDownLatch release = new CountDownLatch(1);

        void reset() {
            started = new CountDownLatch(1);
            release = new CountDownLatch(1);
        }

        void release() {
            release.countDown();
        }

        @Override
        public List<AsrSegment> transcribe(InputStream audio) {
            started.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("等待释放 ASR 超时");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("ASR 被中断", exception);
            }
            return List.of(new AsrSegment(0, 1500, "第一句", null));
        }
    }
}
