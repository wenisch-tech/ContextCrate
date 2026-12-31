package tech.wenisch.contextcrate.web;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.NoSuchElementException;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;

/**
 * Sends refused input and missing items of the browser pages to the error page. Without this,
 * {@link ApiExceptionHandler} would answer a page request with JSON.
 */
@ControllerAdvice(assignableTypes = {UiController.class, HomeUiController.class, AccountController.class,
    EvaluationUiController.class, KnowledgeGraphUiController.class, FeedbackPageController.class, AdminUiController.class, RoleUiController.class})
@Order(Ordered.HIGHEST_PRECEDENCE)
public class UiExceptionHandler {
  @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
  void rejected(RuntimeException error, HttpServletRequest request, HttpServletResponse response) throws IOException {
    send(error, status(error), request, response);
  }

  @ExceptionHandler(NoSuchElementException.class)
  void missing(NoSuchElementException error, HttpServletRequest request, HttpServletResponse response) throws IOException {
    send(error, HttpStatus.NOT_FOUND, request, response);
  }

  static HttpStatus status(RuntimeException error) {
    return error instanceof tech.wenisch.contextcrate.role.LimitExceededException refused ? HttpStatus.valueOf(refused.status()) : HttpStatus.BAD_REQUEST;
  }

  /** Keeps the exception for the error page, which {@code sendError} alone would lose. */
  static void send(Exception error, HttpStatus status, HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    if (error instanceof tech.wenisch.contextcrate.role.LimitExceededException refused && refused.retryAfterSeconds() > 0)
      response.setHeader("Retry-After", String.valueOf(refused.retryAfterSeconds()));
    request.setAttribute(RequestDispatcher.ERROR_EXCEPTION, error);
    response.sendError(status.value());
  }
}
