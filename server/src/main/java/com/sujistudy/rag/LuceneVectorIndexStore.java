package com.sujistudy.rag;

import com.sujistudy.rag.Chunk.ChunkType;
import com.sujistudy.rag.Chunk.Locator;
import com.sujistudy.rag.QdrantClient.SearchHit;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.Tokenizer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.KnnFloatVectorField;
import org.apache.lucene.document.LongPoint;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.FieldInfo;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.IndexableField;
import org.apache.lucene.index.LeafReader;
import org.apache.lucene.index.LeafReaderContext;
import org.apache.lucene.index.StoredFields;
import org.apache.lucene.index.Term;
import org.apache.lucene.index.VectorSimilarityFunction;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.BoostQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.KnnFloatVectorQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.SearcherFactory;
import org.apache.lucene.search.SearcherManager;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TopDocs;
import org.apache.lucene.search.similarities.BM25Similarity;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

@Component
@Profile("desktop")
public class LuceneVectorIndexStore implements VectorIndexStore, DisposableBean {

    private static final Logger LOGGER = LoggerFactory.getLogger(LuceneVectorIndexStore.class);
    private static final int RRF_K = 60;
    private static final String DIMENSION_FILE = "vector-dimension.meta";
    private static final String FIELD_POINT_ID = "point_id";
    private static final String FIELD_MATERIAL_ID = "material_id";
    private static final String FIELD_CHUNK_TYPE = "chunk_type";
    private static final String FIELD_SOURCE_ID = "source_id";
    private static final String FIELD_TEXT = "text";
    private static final String FIELD_PAGE_NO = "page_no";
    private static final String FIELD_SLIDE_NO = "slide_no";
    private static final String FIELD_BLOCK_INDEX = "block_index";
    private static final String FIELD_START_MS = "start_ms";
    private static final String FIELD_END_MS = "end_ms";
    private static final String FIELD_DENSE = "dense";
    private static final String FIELD_SPARSE_TEXT = "sparse_text";
    private static final String SPARSE_HASH_PREFIX = "h:";

    private final Path indexDir;
    private final Analyzer analyzer = new ChineseBigramAnalyzer();
    private final ReentrantLock lock = new ReentrantLock();

    private Directory directory;
    private IndexWriter writer;
    private SearcherManager searcherManager;
    private Integer dimension;
    private boolean closed;

    @Autowired
    public LuceneVectorIndexStore(@Value("${SUJISTUDY_DESKTOP_DATA_DIR:}") String desktopDataDir) {
        this(resolveIndexDir(desktopDataDir));
    }

    public LuceneVectorIndexStore(Path indexDir) {
        if (indexDir == null) {
            throw new IllegalArgumentException("本地索引目录不能为空");
        }
        this.indexDir = indexDir.toAbsolutePath().normalize();
    }

    private static Path resolveIndexDir(String desktopDataDir) {
        Path dataDir;
        if (desktopDataDir != null && !desktopDataDir.isBlank()) {
            dataDir = Paths.get(desktopDataDir.strip());
        } else {
            String localAppData = System.getenv("LOCALAPPDATA");
            if (localAppData != null && !localAppData.isBlank()) {
                dataDir = Paths.get(localAppData, "SujiStudyAI");
            } else {
                dataDir = Paths.get(System.getProperty("user.home", "."), ".sujistudy");
            }
        }
        return dataDir.toAbsolutePath().normalize().resolve("index");
    }

    public Path indexDirectory() {
        return indexDir;
    }

    @Override
    public void ensureCollection() {
        lock.lock();
        try {
            ensureOpenLocked();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void upsert(List<Chunk> chunks, List<float[]> vectors) {
        if (chunks == null || vectors == null) {
            throw new RagUnavailableException("本地索引写入参数不能为空");
        }
        if (chunks.size() != vectors.size()) {
            throw new RagUnavailableException("本地索引写入的片段数量和向量数量不一致");
        }
        if (chunks.isEmpty()) {
            return;
        }
        int newDimension = validateVectors(vectors);
        lock.lock();
        try {
            ensureOpenLocked();
            if (dimension != null && dimension != newDimension) {
                LOGGER.info("检测到向量维度变化 {} -> {}，重建本地索引 {}", dimension, newDimension, indexDir);
                resetIndexLocked();
            }
            if (dimension == null) {
                dimension = newDimension;
                writeDimensionMetadata(newDimension);
            }
            for (int i = 0; i < chunks.size(); i++) {
                Chunk chunk = chunks.get(i);
                if (chunk == null || chunk.id() == null) {
                    throw new RagUnavailableException("本地索引片段缺少编号");
                }
                Document document = toDocument(chunk, vectors.get(i));
                writer.updateDocument(new Term(FIELD_POINT_ID, chunk.id().toString()), document);
            }
            writer.commit();
            searcherManager.maybeRefreshBlocking();
        } catch (IOException exception) {
            throw new RagUnavailableException("本地索引写入失败", exception);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void deleteByMaterial(long materialId) {
        lock.lock();
        try {
            ensureOpenLocked();
            writer.deleteDocuments(LongPoint.newExactQuery(FIELD_MATERIAL_ID, materialId));
            writer.commit();
            searcherManager.maybeRefreshBlocking();
        } catch (IOException exception) {
            throw new RagUnavailableException("本地索引删除失败", exception);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<SearchHit> search(float[] vector, List<Long> materialIds, int limit) {
        List<Long> scope = normalizeScope(materialIds);
        if (scope.isEmpty() || limit <= 0 || vector == null || vector.length == 0 || !isFinite(vector)) {
            return List.of();
        }
        Set<Long> allowed = Set.copyOf(scope);
        lock.lock();
        try {
            ensureOpenLocked();
            if (dimension == null || dimension != vector.length) {
                return List.of();
            }
            IndexSearcher searcher = searcherManager.acquire();
            try {
                if (searcher.getIndexReader().numDocs() == 0) {
                    return List.of();
                }
                Query filter = LongPoint.newSetQuery(FIELD_MATERIAL_ID, scope);
                KnnFloatVectorQuery query = new KnnFloatVectorQuery(FIELD_DENSE, vector, limit, filter);
                TopDocs topDocs = searcher.search(query, limit);
                return readHits(searcher, topDocs, allowed);
            } finally {
                searcherManager.release(searcher);
            }
        } catch (IOException exception) {
            throw new RagUnavailableException("本地向量检索失败", exception);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public List<SearchHit> queryHybrid(float[] denseVector, SparseVector sparseVector, List<Long> materialIds,
                                       int prefetchLimit, int limit) {
        List<Long> scope = normalizeScope(materialIds);
        if (scope.isEmpty() || limit <= 0) {
            return List.of();
        }
        Set<Long> allowed = Set.copyOf(scope);
        int candidatePool = Math.max(1, prefetchLimit > 0 ? prefetchLimit : limit);
        lock.lock();
        try {
            ensureOpenLocked();
            IndexSearcher searcher = searcherManager.acquire();
            try {
                if (searcher.getIndexReader().numDocs() == 0) {
                    return List.of();
                }
                Query filter = LongPoint.newSetQuery(FIELD_MATERIAL_ID, scope);
                List<Chunk> denseRanking = List.of();
                if (denseVector != null && denseVector.length > 0
                        && dimension != null && dimension == denseVector.length && isFinite(denseVector)) {
                    KnnFloatVectorQuery denseQuery =
                            new KnnFloatVectorQuery(FIELD_DENSE, denseVector, candidatePool, filter);
                    TopDocs denseTop = searcher.search(denseQuery, candidatePool);
                    denseRanking = readChunks(searcher, denseTop, allowed, candidatePool);
                }
                List<Chunk> sparseRanking = List.of();
                if (sparseVector != null && !sparseVector.isEmpty()) {
                    Query sparseTextQuery = buildSparseQuery(sparseVector);
                    if (sparseTextQuery != null) {
                        BooleanQuery filteredSparse = new BooleanQuery.Builder()
                                .add(sparseTextQuery, BooleanClause.Occur.MUST)
                                .add(filter, BooleanClause.Occur.FILTER)
                                .build();
                        TopDocs sparseTop = searcher.search(filteredSparse, candidatePool);
                        sparseRanking = readChunks(searcher, sparseTop, allowed, candidatePool);
                    }
                }
                return fuseRrf(denseRanking, sparseRanking, limit);
            } finally {
                searcherManager.release(searcher);
            }
        } catch (IOException exception) {
            throw new RagUnavailableException("本地混合检索失败", exception);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void close() {
        destroy();
    }

    @Override
    public void destroy() {
        lock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            try {
                closeIndexResourcesLocked();
            } catch (IOException exception) {
                LOGGER.warn("关闭本地 Lucene 索引失败", exception);
            }
            analyzer.close();
        } finally {
            lock.unlock();
        }
    }

    private void ensureOpenLocked() {
        if (closed) {
            throw new IllegalStateException("本地 Lucene 索引已关闭");
        }
        if (writer != null) {
            return;
        }
        try {
            Files.createDirectories(indexDir);
            directory = FSDirectory.open(indexDir);
            boolean indexExists = DirectoryReader.indexExists(directory);
            IndexWriterConfig config = new IndexWriterConfig(analyzer)
                    .setOpenMode(IndexWriterConfig.OpenMode.CREATE_OR_APPEND)
                    .setSimilarity(new BM25Similarity());
            writer = new IndexWriter(directory, config);
            searcherManager = new SearcherManager(writer, new SearcherFactory());
            if (indexExists) {
                Integer metadataDimension = readDimensionMetadata();
                dimension = metadataDimension != null ? metadataDimension : readDimensionFromIndex();
            } else {
                dimension = readDimensionMetadata();
            }
        } catch (IOException exception) {
            closeIndexResourcesQuietly();
            throw new RagUnavailableException("打开本地 Lucene 索引失败", exception);
        }
    }

    private void resetIndexLocked() throws IOException {
        closeIndexResourcesLocked();
        deleteIndexFilesLocked();
        dimension = null;
        ensureOpenLocked();
    }

    private void deleteIndexFilesLocked() throws IOException {
        Files.createDirectories(indexDir);
        try (Stream<Path> paths = Files.walk(indexDir)) {
            List<Path> ordered = paths.filter(path -> !path.equals(indexDir))
                    .sorted(Comparator.reverseOrder())
                    .toList();
            for (Path path : ordered) {
                Files.deleteIfExists(path);
            }
        }
    }

    private void closeIndexResourcesLocked() throws IOException {
        IOException failure = null;
        if (searcherManager != null) {
            try {
                searcherManager.close();
            } catch (IOException exception) {
                failure = exception;
            } finally {
                searcherManager = null;
            }
        }
        if (writer != null) {
            try {
                writer.close();
            } catch (IOException exception) {
                failure = appendFailure(failure, exception);
            } finally {
                writer = null;
            }
        }
        if (directory != null) {
            try {
                directory.close();
            } catch (IOException exception) {
                failure = appendFailure(failure, exception);
            } finally {
                directory = null;
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private void closeIndexResourcesQuietly() {
        try {
            closeIndexResourcesLocked();
        } catch (IOException exception) {
            LOGGER.warn("清理本地 Lucene 索引资源失败", exception);
        }
    }

    private static IOException appendFailure(IOException existing, IOException failure) {
        if (existing == null) {
            return failure;
        }
        existing.addSuppressed(failure);
        return existing;
    }

    private Integer readDimensionMetadata() {
        Path metadata = indexDir.resolve(DIMENSION_FILE);
        if (!Files.isRegularFile(metadata)) {
            return null;
        }
        try {
            String text = Files.readString(metadata, StandardCharsets.UTF_8).strip();
            int value = Integer.parseInt(text);
            return value > 0 ? value : null;
        } catch (IOException | NumberFormatException exception) {
            LOGGER.warn("读取本地索引维度元数据失败", exception);
            return null;
        }
    }

    private void writeDimensionMetadata(int value) throws IOException {
        Files.writeString(indexDir.resolve(DIMENSION_FILE), Integer.toString(value), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
    }

    private Integer readDimensionFromIndex() throws IOException {
        try (DirectoryReader reader = DirectoryReader.open(writer)) {
            for (LeafReaderContext context : reader.leaves()) {
                LeafReader leaf = context.reader();
                FieldInfo info = leaf.getFieldInfos().fieldInfo(FIELD_DENSE);
                if (info != null && info.getVectorDimension() > 0) {
                    return info.getVectorDimension();
                }
            }
        }
        return null;
    }

    private Document toDocument(Chunk chunk, float[] vector) {
        Document document = new Document();
        document.add(new StringField(FIELD_POINT_ID, chunk.id().toString(), Field.Store.YES));
        document.add(new LongPoint(FIELD_MATERIAL_ID, chunk.materialId()));
        document.add(new StoredField(FIELD_MATERIAL_ID, chunk.materialId()));
        document.add(new StoredField(FIELD_CHUNK_TYPE, chunk.chunkType().name()));
        document.add(new StoredField(FIELD_SOURCE_ID, chunk.sourceId()));
        String text = chunk.text() == null ? "" : chunk.text();
        document.add(new StoredField(FIELD_TEXT, text));
        Locator locator = chunk.locator() == null ? new Locator(null, null, null, null, null) : chunk.locator();
        if (locator.pageNo() != null) {
            document.add(new StoredField(FIELD_PAGE_NO, locator.pageNo()));
        }
        if (locator.slideNo() != null) {
            document.add(new StoredField(FIELD_SLIDE_NO, locator.slideNo()));
        }
        if (locator.blockIndex() != null) {
            document.add(new StoredField(FIELD_BLOCK_INDEX, locator.blockIndex()));
        }
        if (locator.startMs() != null) {
            document.add(new StoredField(FIELD_START_MS, locator.startMs()));
        }
        if (locator.endMs() != null) {
            document.add(new StoredField(FIELD_END_MS, locator.endMs()));
        }
        document.add(new KnnFloatVectorField(FIELD_DENSE, vector, VectorSimilarityFunction.COSINE));
        document.add(new TextField(FIELD_SPARSE_TEXT, text, Field.Store.NO));
        return document;
    }

    private Query buildSparseQuery(SparseVector sparseVector) {
        Map<Integer, Float> weights = new LinkedHashMap<>();
        List<Integer> indices = sparseVector.indices();
        List<Float> values = sparseVector.values();
        for (int i = 0; i < indices.size(); i++) {
            Integer index = indices.get(i);
            Float weight = values.get(i);
            if (index == null || index < 0 || weight == null || !Float.isFinite(weight) || weight <= 0f) {
                continue;
            }
            weights.merge(index, weight, Math::max);
        }
        if (weights.isEmpty()) {
            return null;
        }
        BooleanQuery.Builder builder = new BooleanQuery.Builder();
        int clauses = 0;
        for (Map.Entry<Integer, Float> entry : weights.entrySet()) {
            Term term = new Term(FIELD_SPARSE_TEXT, SPARSE_HASH_PREFIX + entry.getKey());
            Query termQuery = new TermQuery(term);
            float weight = entry.getValue();
            if (weight != 1.0f) {
                termQuery = new BoostQuery(termQuery, weight);
            }
            builder.add(termQuery, BooleanClause.Occur.SHOULD);
            clauses++;
        }
        if (clauses == 0) {
            return null;
        }
        builder.setMinimumNumberShouldMatch(1);
        return builder.build();
    }

    private List<Chunk> readChunks(IndexSearcher searcher, TopDocs topDocs, Set<Long> allowed, int limit)
            throws IOException {
        List<Chunk> chunks = new ArrayList<>();
        StoredFields storedFields = searcher.storedFields();
        int count = Math.min(limit, topDocs.scoreDocs.length);
        for (int i = 0; i < count; i++) {
            ScoreDoc scoreDoc = topDocs.scoreDocs[i];
            Document document = storedFields.document(scoreDoc.doc);
            Chunk chunk = toChunk(document);
            if (chunk != null && allowed.contains(chunk.materialId())) {
                chunks.add(chunk);
            }
        }
        return chunks;
    }

    private List<SearchHit> readHits(IndexSearcher searcher, TopDocs topDocs, Set<Long> allowed) throws IOException {
        List<SearchHit> hits = new ArrayList<>();
        StoredFields storedFields = searcher.storedFields();
        for (ScoreDoc scoreDoc : topDocs.scoreDocs) {
            if (!Float.isFinite(scoreDoc.score)) {
                continue;
            }
            Document document = storedFields.document(scoreDoc.doc);
            Chunk chunk = toChunk(document);
            if (chunk != null && allowed.contains(chunk.materialId())) {
                hits.add(new SearchHit(chunk, scoreDoc.score));
            }
        }
        return hits;
    }

    private static Chunk toChunk(Document document) {
        String pointId = document.get(FIELD_POINT_ID);
        String chunkType = document.get(FIELD_CHUNK_TYPE);
        String text = document.get(FIELD_TEXT);
        Long materialId = storedLong(document, FIELD_MATERIAL_ID);
        Long sourceId = storedLong(document, FIELD_SOURCE_ID);
        if (pointId == null || chunkType == null || materialId == null || sourceId == null) {
            return null;
        }
        UUID id;
        ChunkType type;
        try {
            id = UUID.fromString(pointId);
            type = ChunkType.valueOf(chunkType);
        } catch (IllegalArgumentException exception) {
            return null;
        }
        Integer pageNo = storedInt(document, FIELD_PAGE_NO);
        Integer slideNo = storedInt(document, FIELD_SLIDE_NO);
        Integer blockIndex = storedInt(document, FIELD_BLOCK_INDEX);
        Long startMs = storedLong(document, FIELD_START_MS);
        Long endMs = storedLong(document, FIELD_END_MS);
        Locator locator = new Locator(pageNo, slideNo, blockIndex, startMs, endMs);
        return new Chunk(id, materialId, type, sourceId, text == null ? "" : text, locator);
    }

    private static Integer storedInt(Document document, String fieldName) {
        Long value = storedLong(document, fieldName);
        return value == null ? null : Math.toIntExact(value);
    }

    private static Long storedLong(Document document, String fieldName) {
        for (IndexableField field : document.getFields(fieldName)) {
            if (!field.fieldType().stored()) {
                continue;
            }
            Number numeric = field.numericValue();
            if (numeric != null) {
                return numeric.longValue();
            }
            String string = field.stringValue();
            if (string != null && !string.isBlank()) {
                try {
                    return Long.parseLong(string);
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private static List<SearchHit> fuseRrf(List<Chunk> denseRanking, List<Chunk> sparseRanking, int limit) {
        Map<UUID, Chunk> chunks = new LinkedHashMap<>();
        Map<UUID, Double> scores = new LinkedHashMap<>();
        addRanking(denseRanking, chunks, scores);
        addRanking(sparseRanking, chunks, scores);
        return scores.entrySet().stream()
                .sorted(Comparator.<Map.Entry<UUID, Double>>comparingDouble(Map.Entry::getValue).reversed()
                        .thenComparing(entry -> entry.getKey().toString()))
                .limit(limit)
                .map(entry -> new SearchHit(chunks.get(entry.getKey()), entry.getValue()))
                .toList();
    }

    private static void addRanking(List<Chunk> ranking, Map<UUID, Chunk> chunks, Map<UUID, Double> scores) {
        for (int rank = 0; rank < ranking.size(); rank++) {
            Chunk chunk = ranking.get(rank);
            chunks.putIfAbsent(chunk.id(), chunk);
            scores.merge(chunk.id(), 1.0d / (RRF_K + rank), Double::sum);
        }
    }

    private static List<Long> normalizeScope(List<Long> materialIds) {
        if (materialIds == null || materialIds.isEmpty()) {
            return List.of();
        }
        return materialIds.stream().filter(Objects::nonNull).distinct().toList();
    }

    private static int validateVectors(List<float[]> vectors) {
        int expected = -1;
        for (float[] vector : vectors) {
            if (vector == null || vector.length == 0) {
                throw new RagUnavailableException("向量不能为空");
            }
            if (expected < 0) {
                expected = vector.length;
            } else if (vector.length != expected) {
                throw new RagUnavailableException("向量维度不一致");
            }
            if (!isFinite(vector)) {
                throw new RagUnavailableException("向量包含非有限数值");
            }
        }
        return expected;
    }

    private static boolean isFinite(float[] vector) {
        for (float value : vector) {
            if (!Float.isFinite(value)) {
                return false;
            }
        }
        return true;
    }

    private static final class ChineseBigramAnalyzer extends Analyzer {
        @Override
        protected TokenStreamComponents createComponents(String fieldName) {
            return new TokenStreamComponents(new ChineseBigramTokenizer());
        }
    }

    private static final class ChineseBigramTokenizer extends Tokenizer {
        private final CharTermAttribute termAtt = addAttribute(CharTermAttribute.class);
        private List<String> tokens = List.of();
        private int index;

        @Override
        public void reset() throws IOException {
            super.reset();
            StringBuilder text = new StringBuilder();
            Reader reader = input;
            char[] buffer = new char[2048];
            int read;
            while ((read = reader.read(buffer)) != -1) {
                text.append(buffer, 0, read);
            }
            tokens = tokenize(text.toString());
            index = 0;
        }

        @Override
        public boolean incrementToken() {
            clearAttributes();
            if (index >= tokens.size()) {
                return false;
            }
            termAtt.setEmpty().append(tokens.get(index++));
            return true;
        }

        private static List<String> tokenize(String text) {
            if (text == null || text.isEmpty()) {
                return List.of();
            }
            List<String> result = new ArrayList<>();
            String normalized = text.toLowerCase(Locale.ROOT);
            List<Integer> chinese = new ArrayList<>();
            StringBuilder latin = new StringBuilder();
            int offset = 0;
            while (offset < normalized.length()) {
                int codePoint = normalized.codePointAt(offset);
                offset += Character.charCount(codePoint);
                if (isChinese(codePoint)) {
                    flushLatin(latin, result);
                    chinese.add(codePoint);
                } else {
                    flushChinese(chinese, result);
                    if (isLatinOrDigit(codePoint)) {
                        latin.appendCodePoint(codePoint);
                    } else {
                        flushLatin(latin, result);
                    }
                }
            }
            flushChinese(chinese, result);
            flushLatin(latin, result);
            return result;
        }

        private static void flushChinese(List<Integer> chinese, List<String> result) {
            if (chinese.isEmpty()) {
                return;
            }
            for (int i = 0; i < chinese.size(); i++) {
                String current = new String(Character.toChars(chinese.get(i)));
                addTerm("c:" + current, result);
                if (i + 1 < chinese.size()) {
                    addTerm("b:" + current + new String(Character.toChars(chinese.get(i + 1))), result);
                }
            }
            chinese.clear();
        }

        private static void flushLatin(StringBuilder latin, List<String> result) {
            if (!latin.isEmpty()) {
                addTerm("w:" + latin, result);
                latin.setLength(0);
            }
        }

        private static void addTerm(String term, List<String> result) {
            result.add(term);
            result.add(SPARSE_HASH_PREFIX + SparseVectorEncoder.indexFor(term));
        }

        private static boolean isChinese(int codePoint) {
            return (codePoint >= 0x4e00 && codePoint <= 0x9fff)
                    || (codePoint >= 0x3400 && codePoint <= 0x4dbf)
                    || (codePoint >= 0xf900 && codePoint <= 0xfaff)
                    || (codePoint >= 0x20000 && codePoint <= 0x2a6df);
        }

        private static boolean isLatinOrDigit(int codePoint) {
            return (codePoint >= 'a' && codePoint <= 'z') || (codePoint >= '0' && codePoint <= '9');
        }
    }
}
