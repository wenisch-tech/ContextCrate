package tech.wenisch.contextcrate.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tech.wenisch.contextcrate.answer.RagSettingsService;
import tech.wenisch.contextcrate.config.ContextCrateProperties;
import tech.wenisch.contextcrate.domain.RagSettings;
import tech.wenisch.contextcrate.repository.RagSettingsRepository;
import tech.wenisch.contextcrate.service.CrateAccessService;

/** The per-crate switch that lets clients of the OpenAI-compatible endpoint bring their own tools. */
class RagSettingsClientToolsTest {
  private final UUID crateId = UUID.randomUUID();
  private final RagSettings stored = new RagSettings(crateId, false, true, true, true, true, true, "revise-once", "hybrid", 8);

  @Test
  void clientToolsAreOffByDefaultSoExistingCratesKeepRefusingThem() {
    assertThat(stored.isAllowClientTools()).isFalse();
  }

  @Test
  void theServiceSwitchesThemOnAndOff() {
    var repository = mock(RagSettingsRepository.class);
    when(repository.findById(crateId)).thenReturn(Optional.of(stored));
    when(repository.save(any())).thenAnswer(i -> i.getArgument(0));
    var properties = mock(ContextCrateProperties.class);
    when(properties.answering()).thenReturn(mock(ContextCrateProperties.Answering.class));
    var service = new RagSettingsService(repository, properties);

    assertThat(service.updateAllowClientTools(crateId, true).isAllowClientTools()).isTrue();
    assertThat(service.updateAllowClientTools(crateId, false).isAllowClientTools()).isFalse();
  }

  @Test
  void theSettingIsPartOfTheJsonThatSettingsAndCrateExportShow() throws Exception {
    stored.updateAllowClientTools(true);

    var json = new ObjectMapper().valueToTree(stored);

    assertThat(json.path("allowClientTools").asBoolean()).isTrue();
  }

  private CrateSettingsApiController api(RagSettingsService rag) {
    when(rag.current(crateId)).thenReturn(stored);
    return new CrateSettingsApiController(mock(CrateAccessService.class), rag,
        mock(tech.wenisch.contextcrate.config.RuntimeProviderSettings.class),
        mock(tech.wenisch.contextcrate.service.IndexRebuildService.class),
        mock(tech.wenisch.contextcrate.service.SharedModelService.class));
  }

  private static CrateSettingsApiController.RagRequest request(String extra) throws Exception {
    return new ObjectMapper().readValue("""
        {"strictGrounding":true,"allowClientHistory":true,"inlineCitations":true,"structuredSources":true,
         "retrievalMode":"hybrid","sourceLimit":8%s}""".formatted(extra), CrateSettingsApiController.RagRequest.class);
  }

  @Test
  void theSettingsApiTurnsThemOnWhenAsked() throws Exception {
    var rag = mock(RagSettingsService.class);

    api(rag).rag(crateId, request(",\"allowClientTools\":true"));

    verify(rag).updateAllowClientTools(crateId, true);
  }

  @Test
  void aRequestThatDoesNotMentionThemLeavesTheSettingAlone() throws Exception {
    var rag = mock(RagSettingsService.class);

    api(rag).rag(crateId, request(""));

    verify(rag, never()).updateAllowClientTools(any(), org.mockito.ArgumentMatchers.anyBoolean());
  }
}
