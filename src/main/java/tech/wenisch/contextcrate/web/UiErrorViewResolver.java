package tech.wenisch.contextcrate.web;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.webmvc.autoconfigure.error.ErrorViewResolver;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.ModelAndView;

/**
 * The error page for browsers, with a text that can be copied into a bug report. API clients are not
 * affected: this is only asked when HTML is requested. Exception details are for administrators;
 * everyone else gets a reference that is also written to the log.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class UiErrorViewResolver implements ErrorViewResolver {
  private static final Logger log = LoggerFactory.getLogger(UiErrorViewResolver.class);
  private static final int MAX_DETAILS = 20_000;

  @Override
  public ModelAndView resolveErrorView(HttpServletRequest request, HttpStatus status, Map<String, Object> model) {
    String reference = UUID.randomUUID().toString().substring(0, 8);
    Throwable error = request.getAttribute(RequestDispatcher.ERROR_EXCEPTION) instanceof Throwable t ? t : null;
    String path = request.getAttribute(RequestDispatcher.ERROR_REQUEST_URI) instanceof String uri ? uri : request.getRequestURI();
    Object method = model.getOrDefault("method", request.getAttribute("jakarta.servlet.error.method"));
    String requestLine = (method == null ? request.getMethod() : method) + " " + path;

    if (status.is5xxServerError()) log.error("Error {} ({}) on {}", reference, status.value(), requestLine, error);
    else if (error != null) log.warn("Error {} ({}) on {}: {}", reference, status.value(), requestLine, error.toString());

    String message = message(status, error);
    var details = new StringBuilder()
        .append("Reference: ").append(reference)
        .append("\nTime: ").append(Instant.now().truncatedTo(ChronoUnit.SECONDS))
        .append("\nStatus: ").append(status.value()).append(' ').append(status.getReasonPhrase())
        .append("\nRequest: ").append(requestLine)
        .append("\nMessage: ").append(message);
    if (error != null && request.isUserInRole("ADMIN")) {
      var trace = new StringWriter();
      error.printStackTrace(new PrintWriter(trace));
      details.append("\n\n").append(trace);
    }
    var page = new ModelAndView("error");
    page.setStatus(status);
    page.addObject("status", status.value());
    page.addObject("heading", heading(status));
    page.addObject("message", message);
    page.addObject("details", details.length() > MAX_DETAILS ? details.substring(0, MAX_DETAILS) : details.toString());
    return page;
  }

  private static String message(HttpStatus status, Throwable error) {
    if (error instanceof tech.wenisch.contextcrate.role.LimitExceededException) return error.getMessage();
    return switch (status) {
      case BAD_REQUEST -> (error instanceof IllegalArgumentException || error instanceof IllegalStateException)
          && error.getMessage() != null ? error.getMessage() : "The request could not be processed.";
      case FORBIDDEN -> "You may not do this. If your session has expired, go back, reload the page and try again.";
      case NOT_FOUND -> "This page or item does not exist.";
      default -> status.is5xxServerError()
          ? "Something went wrong on the server. Copy the details below when you report it."
          : "The request could not be processed.";
    };
  }

  private static String heading(HttpStatus status) {
    return switch (status) {
      case BAD_REQUEST -> "The request was rejected";
      case FORBIDDEN -> "Access denied";
      case NOT_FOUND -> "Not found";
      case CONFLICT, TOO_MANY_REQUESTS -> "Limit reached";
      default -> "Something went wrong";
    };
  }
}
