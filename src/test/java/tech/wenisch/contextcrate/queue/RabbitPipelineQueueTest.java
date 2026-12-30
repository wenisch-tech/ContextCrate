package tech.wenisch.contextcrate.queue;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import tech.wenisch.contextcrate.domain.PipelineTypes.WorkStage;
import tech.wenisch.contextcrate.repository.PipelineWorkItemRepository;

class RabbitPipelineQueueTest {

  @Test
  void claimAsksForAMessageWithoutWaiting() {
    var rabbit = mock(RabbitTemplate.class);
    var queue = new RabbitPipelineQueue(rabbit, mock(PipelineWorkItemRepository.class), null);
    var stage = WorkStage.values()[0];

    queue.claim(stage);

    verify(rabbit).receiveAndConvert("contextcrate." + stage.name().toLowerCase(), 0);
  }
}
