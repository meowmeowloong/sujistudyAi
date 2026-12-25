package com.sujistudy.desktop;

import com.sujistudy.entity.Material;
import com.sujistudy.entity.VideoSegment;
import com.sujistudy.controller.DesktopController;
import com.sujistudy.lock.LocalRowLockManager;
import com.sujistudy.mapper.VideoSegmentMapper;
import com.sujistudy.rag.Chunk;
import com.sujistudy.rag.ChunkRetriever;
import com.sujistudy.rag.EmbeddingClient;
import com.sujistudy.rag.LuceneVectorIndexStore;
import com.sujistudy.rag.MaterialIndexService;
import com.sujistudy.rag.QdrantClient;
import com.sujistudy.rag.VectorIndexStore;
import com.sujistudy.service.InProcessTaskQueueGateway;
import com.sujistudy.service.DesktopOnboardingService;
import com.sujistudy.service.FfmpegBinaryResolver;
import com.sujistudy.service.MaterialService;
import com.sujistudy.service.MaterialPreprocessService;
import com.sujistudy.service.TaskQueueGateway;
import com.sujistudy.storage.LocalStorageProvider;
import com.sujistudy.storage.MinioStorageProvider;
import com.sujistudy.storage.StorageProvider;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.ApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@ActiveProfiles("desktop")
@AutoConfigureMockMvc
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DesktopContextBootTest {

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
    private DataSource dataSource;

    @Autowired
    private StorageProvider storageProvider;

    @Autowired
    private VectorIndexStore vectorIndexStore;

    @Autowired
    private TaskQueueGateway taskQueueGateway;

    @Autowired
    private LocalRowLockManager localRowLockManager;

    @Autowired
    private ApplicationContext applicationContext;

    @Autowired
    private MaterialService materialService;

    @Autowired
    private MaterialPreprocessService materialPreprocessService;

    @Autowired
    private MaterialIndexService materialIndexService;

    @Autowired
    private ChunkRetriever chunkRetriever;

    @Autowired
    private VideoSegmentMapper videoSegmentMapper;

    @Autowired
    private DesktopController desktopController;

    @Autowired
    private DesktopOnboardingService desktopOnboardingService;

    @Autowired
    private FfmpegBinaryResolver ffmpegBinaryResolver;

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private EmbeddingClient embeddingClient;

    @BeforeEach
    void stubEmbedding() {
        when(embeddingClient.embed(anyList())).thenAnswer(invocation -> {
            List<String> texts = invocation.getArgument(0);
            return texts.stream().map(DesktopContextBootTest::vectorFor).toList();
        });
    }

    @AfterAll
    static void removeFallbackDesktopDirectory() throws IOException {
        Path fallback = Path.of(System.getProperty("java.io.tmpdir"),
                "SujiStudyAI-" + ProcessHandle.current().pid());
        if (!Files.exists(fallback)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(fallback)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(path);
            }
        }
    }

    @Test
    void bootsFullDesktopContextWithoutExternalServicesAndRunsEndToEndRagSmoke() throws Exception {
        assertThat(dataSource).isNotNull();
        assertThat(storageProvider).isInstanceOf(LocalStorageProvider.class);
        assertThat(((LocalStorageProvider) storageProvider).root())
                .isEqualTo(tempDir.resolve("data/storage").toAbsolutePath().normalize());
        assertThat(vectorIndexStore).isInstanceOf(LuceneVectorIndexStore.class);
        assertThat(((LuceneVectorIndexStore) vectorIndexStore).indexDirectory())
                .isEqualTo(tempDir.resolve("data/index").toAbsolutePath().normalize());
        assertThat(taskQueueGateway).isInstanceOf(InProcessTaskQueueGateway.class);
        assertThat(materialPreprocessService.maxAttempts()).isEqualTo(1);
        assertThat(localRowLockManager.supportsSelectForUpdate()).isFalse();
        assertThat(applicationContext.getBeansOfType(MinioStorageProvider.class)).isEmpty();
        assertThat(applicationContext.getBeansOfType(QdrantClient.class)).isEmpty();
        assertThat(desktopController).isNotNull();
        assertThat(desktopOnboardingService).isNotNull();
        assertThat(ffmpegBinaryResolver).isNotNull();
        assertThat(ffmpegBinaryResolver.resolveFfmpeg()).isNotBlank();
        assertThat(ffmpegBinaryResolver.resolveFfprobe()).isNotBlank();
        assertThat(desktopOnboardingService.machineCodeHash()).matches("[0-9a-f]{64}");

        mockMvc.perform(get("/api/desktop/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deployMode").value("desktop"))
                .andExpect(jsonPath("$.onboardingCompleted").value(false))
                .andExpect(jsonPath("$.machineCodeHash").isString())
                .andExpect(jsonPath("$.ffmpeg").exists());

        Material material = materialService.create("VIDEO", "桌面端本地视频冒烟", 1L);
        VideoSegment segment = new VideoSegment();
        segment.setMaterialId(material.getId());
        segment.setStartMs(0L);
        segment.setEndMs(1500L);
        segment.setText("TCP 三次握手用于建立可靠连接。");
        videoSegmentMapper.insert(segment);

        assertThat(materialIndexService.indexMaterial(material.getId())).isEqualTo(1);

        List<Chunk> chunks = chunkRetriever.retrieve("三次握手", List.of(material.getId()));
        assertThat(chunks).isNotEmpty();
        assertThat(chunks.get(0).materialId()).isEqualTo(material.getId());
        assertThat(chunks.get(0).text()).contains("三次握手");

        Files.writeString(tempDir.resolve("probe.txt"), "ok");
        assertThat(Files.readString(tempDir.resolve("probe.txt"))).isEqualTo("ok");
    }

    private static float[] vectorFor(String text) {
        if (text != null && text.contains("三次握手")) {
            return new float[]{1f, 0f, 0f, 0f};
        }
        return new float[]{0f, 1f, 0f, 0f};
    }
}
