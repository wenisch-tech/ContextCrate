package tech.wenisch.contextcrate.web;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.servlet.RequestDispatcher;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

class UiErrorViewResolverTest {
  private final UiErrorViewResolver resolver = new UiErrorViewResolver();

  private Map<String, Object> resolve(HttpStatus status, Exception error) {
    var request = new MockHttpServletRequest("GET", "/x");
    request.setAttribute(RequestDispatcher.ERROR_EXCEPTION, error);
    return resolver.resolveErrorView(request, status, Map.of()).getModel();
  }

  @Test
  void othersThanAdministratorsSeeNoInternals() {
    var model = resolve(HttpStatus.INTERNAL_SERVER_ERROR, new IllegalStateException("select secret from t"));

    assertThat((String) model.get("details")).contains("Reference: ").doesNotContain("secret", "IllegalStateException");
  }

  @Test
  void theReasonForRejectedInputIsShownToEveryone() {
    var model = resolve(HttpStatus.BAD_REQUEST, new IllegalArgumentException("name is required"));

    assertThat(model.get("message")).isEqualTo("name is required");
  }
}
