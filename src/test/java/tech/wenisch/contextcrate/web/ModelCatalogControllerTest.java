package tech.wenisch.contextcrate.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import tech.wenisch.contextcrate.config.ContextCrateProperties;
import tech.wenisch.contextcrate.config.RuntimeProviderSettings;
import tech.wenisch.contextcrate.domain.CrateMember;
import tech.wenisch.contextcrate.domain.ProviderSettings;
import tech.wenisch.contextcrate.evaluation.EvaluationSettingsService;
import tech.wenisch.contextcrate.service.CrateAccessService;
import tech.wenisch.contextcrate.service.ModelCatalogService;
import tech.wenisch.contextcrate.service.ModelCatalogService.Protocol;
import tech.wenisch.contextcrate.service.SharedModelService;
import tech.wenisch.contextcrate.service.UserAdministrationService;

class ModelCatalogControllerTest {
  private final UUID crateId = UUID.randomUUID();
  private final ModelCatalogService catalog = mock(ModelCatalogService.class);
  private final CrateAccessService access = mock(CrateAccessService.class);
  private final RuntimeProviderSettings providers = mock(RuntimeProviderSettings.class);
  private final ProviderSettings own = mock(ProviderSettings.class);
  private final ContextCrateProperties properties = mock(ContextCrateProperties.class, RETURNS_DEEP_STUBS);
  private final UserAdministrationService administration = mock(UserAdministrationService.class);
  private final ModelCatalogController controller = new ModelCatalogController(catalog, access, providers,
      mock(EvaluationSettingsService.class), mock(SharedModelService.class), administration, properties);

  @BeforeEach
  void setUp() {
    when(providers.allowCustomEndpoints(any())).thenReturn(true);
    when(providers.current(crateId)).thenReturn(own);
    when(properties.answering().openaiCompatible().baseUrl()).thenReturn("https://default.example/v1");
    when(properties.answering().openaiCompatible().apiKey()).thenReturn("default-key");
    when(catalog.list(any(), any(), any())).thenReturn(List.of("m"));
  }

  private static <T> T any() { return org.mockito.ArgumentMatchers.any(); }

  @Test
  void usesTheStoredKeyOnlyForTheUrlItBelongsTo() {
    when(own.getAnsweringBaseUrl()).thenReturn("https://own.example/v1");
    when(own.getAnsweringApiKey()).thenReturn("own-key");

    controller.provider(crateId, "answering", "https://own.example/v1/", "");
    verify(catalog).list(Protocol.OPENAI, "https://own.example/v1/", "own-key");

    controller.provider(crateId, "answering", "https://elsewhere.example/v1", "");
    verify(catalog).list(Protocol.OPENAI, "https://elsewhere.example/v1", "");

    // The installation key belongs to the installation URL, not to the crate's own one.
    controller.provider(crateId, "answering", "https://default.example/v1", "");
    verify(catalog).list(Protocol.OPENAI, "https://default.example/v1", "");
  }

  @Test
  void theInstallationKeyIsUsedForTheInstallationUrlOnly() {
    controller.provider(crateId, "answering", "https://default.example/v1", "");
    verify(catalog).list(Protocol.OPENAI, "https://default.example/v1", "default-key");

    when(own.getAnsweringBaseUrl()).thenReturn("https://own.example/v1");
    controller.provider(crateId, "answering", "https://own.example/v1", "");
    verify(catalog).list(Protocol.OPENAI, "https://own.example/v1", null);
  }

  @Test
  void onlyOwnersMayLookUpAndOnlyWhereCustomEndpointsAreAllowed() {
    when(providers.allowCustomEndpoints(any())).thenReturn(false);
    assertThatThrownBy(() -> controller.provider(crateId, "answering", "https://x.example", "k"))
        .isInstanceOf(AccessDeniedException.class);
    assertThatThrownBy(() -> controller.judge(crateId, "https://x.example", "k")).isInstanceOf(AccessDeniedException.class);

    when(providers.allowCustomEndpoints(any())).thenReturn(true);
    doThrow(new AccessDeniedException("no")).when(access).requireMutable(crateId, CrateMember.Role.OWNER);
    assertThatThrownBy(() -> controller.provider(crateId, "answering", "https://x.example", "k"))
        .isInstanceOf(AccessDeniedException.class);
    doThrow(new AccessDeniedException("no")).when(administration).requireAdmin();
    assertThatThrownBy(() -> controller.shared("ANSWER", null, "https://x.example", "k"))
        .isInstanceOf(AccessDeniedException.class);
    verifyNoInteractions(catalog);
  }

  @Test
  void lookupFailuresBecomeAMessage() {
    when(catalog.list(any(), any(), any())).thenThrow(new IllegalArgumentException("No model list"));

    var response = controller.provider(crateId, "answering", "https://x.example", "k");

    assertThat(response.getStatusCode().value()).isEqualTo(400);
    assertThat(response.getBody()).containsEntry("error", "No model list");
  }
}
