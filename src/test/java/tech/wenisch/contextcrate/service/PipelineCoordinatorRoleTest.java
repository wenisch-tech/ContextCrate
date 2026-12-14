package tech.wenisch.contextcrate.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import tech.wenisch.contextcrate.config.ContextCrateProperties;
import tech.wenisch.contextcrate.crawl.HttpCrawler;
import tech.wenisch.contextcrate.domain.PipelineTypes.WorkStage;
import tech.wenisch.contextcrate.queue.PipelineMessage;
import tech.wenisch.contextcrate.queue.PipelineQueue;

class PipelineCoordinatorRoleTest {
  @Test
  void controlPlaneDoesNotClaimWorkerStages() {
    PipelineQueue queue = mock(PipelineQueue.class);
    ContextCrateProperties properties =
        new ContextCrateProperties(
            "distributed",
            "control-plane",
            null,
            null,
            null,
            null,
            new ContextCrateProperties.Worker(1, 30, 3),
            null);
    PipelineCoordinator coordinator =
        new PipelineCoordinator(
            queue,
            new ObjectMapper(),
            mock(HttpCrawler.class),
            mock(DocumentParser.class),
            mock(ExtractionService.class),
            mock(DocumentIndexer.class),
            properties,
            new SimpleMeterRegistry());

    coordinator.poll();

    verify(queue, never()).claim(any());
  }

  @Test
  void renewsTheLeaseOnlyWhileWorkIsInFlight() throws Exception {
    PipelineQueue queue = mock(PipelineQueue.class);
    DocumentIndexer indexer = mock(DocumentIndexer.class);
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    doAnswer(i -> { started.countDown(); release.await(); return null; }).when(indexer).index(any());
    UUID crateId = UUID.randomUUID();
    var message = PipelineMessage.create(crateId, WorkStage.INDEX,
        IngestionService.payload(crateId, UUID.randomUUID(), UUID.randomUUID()), UUID.randomUUID(), "key", 0);
    when(queue.claim(any())).thenReturn(Optional.empty());
    when(queue.claim(WorkStage.INDEX)).thenReturn(Optional.of(message));
    var coordinator = new PipelineCoordinator(queue, new ObjectMapper(), mock(HttpCrawler.class),
        mock(DocumentParser.class), mock(ExtractionService.class), indexer,
        new ContextCrateProperties("standalone", "indexer", null, null, null, null,
            new ContextCrateProperties.Worker(1, 30, 3), null),
        new SimpleMeterRegistry());

    coordinator.poll();
    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
    coordinator.renewLeases();
    verify(queue).renew(List.of(message.id()));

    release.countDown();
    coordinator.shutdown();
    coordinator.renewLeases();
    verify(queue, times(1)).renew(any());
  }
}
