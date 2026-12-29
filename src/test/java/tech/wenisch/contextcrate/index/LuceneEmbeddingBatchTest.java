package tech.wenisch.contextcrate.index;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tech.wenisch.contextcrate.config.ContextCrateProperties;
import tech.wenisch.contextcrate.domain.Crate;
import tech.wenisch.contextcrate.domain.DocumentChunk;
import tech.wenisch.contextcrate.domain.NormalizedDocument;
import tech.wenisch.contextcrate.embedding.EmbeddingProvider;
import tech.wenisch.contextcrate.repository.CrateRepository;
import tech.wenisch.contextcrate.storage.Hashing;

class LuceneEmbeddingBatchTest {
  @TempDir Path temporary;

  @Test
  void writesNothingForACrateWhosePurgeStartedWhileItWasEmbedding() throws Exception {
    UUID crateId = UUID.randomUUID();
    var crate = new Crate(crateId, "Purged", null, null);
    CrateRepository crates = mock(CrateRepository.class);
    when(crates.findById(crateId)).thenReturn(Optional.of(crate));
    EmbeddingProvider embeddings = mock(EmbeddingProvider.class);
    when(embeddings.available()).thenReturn(true);
    when(embeddings.embedDocuments(any())).thenAnswer(invocation -> {
      crate.deleting();
      return List.of(new float[] {1f, 0f});
    });
    var document = new NormalizedDocument(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "https://example.test/a",
        "Guide", null, null, null, "Body", Hashing.sha256("Body"), "{}");
    document.assignCrate(crateId);

    try (var index = new LuceneSearchIndex(properties(), embeddings, crates)) {
      index.upsert(document, List.of());

      assertThat(temporary.resolve("crates").resolve(crateId.toString())).doesNotExist();
    }
  }

  private ContextCrateProperties properties() {
    return new ContextCrateProperties("standalone", "all", new ContextCrateProperties.Queue("local"),
        new ContextCrateProperties.Database("h2"), null, new ContextCrateProperties.Index("lucene", temporary, null, "contextcrate"), null, null);
  }

  @Test
  void embedsADocumentAndItsChunksInBatchesInsteadOfOneRequestEach() throws Exception {
    UUID crateId = UUID.randomUUID();
    CrateRepository crates = mock(CrateRepository.class);
    when(crates.findById(crateId)).thenReturn(Optional.of(new Crate(crateId, "Batches", null, null)));
    var batchSizes = new ArrayList<Integer>();
    EmbeddingProvider embeddings = mock(EmbeddingProvider.class);
    when(embeddings.available()).thenReturn(true);
    when(embeddings.embedDocuments(any())).thenAnswer(invocation -> {
      List<String> texts = invocation.getArgument(0);
      batchSizes.add(texts.size());
      return texts.stream().map(text -> new float[] {1f, 0f}).toList();
    });
    var document = new NormalizedDocument(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "https://example.test/a",
        "Guide", null, null, null, "Body", Hashing.sha256("Body"), "{}");
    document.assignCrate(crateId);
    var chunks = IntStream.range(0, 70).mapToObj(i -> {
      var chunk = new DocumentChunk(UUID.randomUUID(), document.getId(), i, null, "chunk " + i, Hashing.sha256("chunk " + i));
      chunk.assignCrate(crateId);
      return ChunkRetrievalRecord.standard(chunk);
    }).toList();

    try (var index = new LuceneSearchIndex(properties(), embeddings, crates)) {
      index.upsert(document, chunks);

      assertThat(batchSizes).containsExactly(32, 32, 7);
      assertThat(index.health(crateId).documents()).isEqualTo(71);
    }
  }
}
