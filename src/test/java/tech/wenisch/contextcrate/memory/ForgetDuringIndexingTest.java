package tech.wenisch.contextcrate.memory;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import tech.wenisch.contextcrate.domain.NormalizedDocument;
import tech.wenisch.contextcrate.index.SearchIndex;
import tech.wenisch.contextcrate.repository.*;
import tech.wenisch.contextcrate.service.*;

/** An entry forgotten while it is being indexed must neither stay in the index nor be written back. */
class ForgetDuringIndexingTest {
  @Test
  void removesWhatItWroteWhenTheRowIsGone() throws Exception {
    var documents = mock(NormalizedDocumentRepository.class);
    var index = mock(SearchIndex.class);
    var indexer = new DocumentIndexer(documents, mock(DocumentChunkRepository.class), index,
        mock(CrateIndexGenerationRepository.class), mock(ExtractionService.class), mock(RetrievalPreparationService.class),
        mock(PlatformTransactionManager.class));
    UUID crateId = UUID.randomUUID(), id = UUID.randomUUID();
    var document = new NormalizedDocument(id, UUID.randomUUID(), UUID.randomUUID(), "memory://" + id, "t", null, null, null,
        "secret", "hash", "{}");
    document.assignCrate(crateId);
    document.version(UUID.randomUUID(), "memory://" + id, 1);
    when(documents.findById(id)).thenReturn(Optional.of(document));
    when(documents.findByCrateIdAndSourceIdAndIdentityUriAndCurrentVersionFalse(any(), any(), any())).thenReturn(List.of());
    when(documents.markIndexed(eq(id), any())).thenReturn(0);

    indexer.index(new PipelinePayload(crateId, document.getRunId(), id));

    verify(index).delete(crateId, id);
    verify(documents, never()).save(any());
  }
}
