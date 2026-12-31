package tech.wenisch.contextcrate.web;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tech.wenisch.contextcrate.answer.AnswerCancelledException;
import tech.wenisch.contextcrate.answer.AnswerService;
import tech.wenisch.contextcrate.domain.CrateMember;
import tech.wenisch.contextcrate.service.CrateAccessService;

/**
 * The answer as a server-sent event stream: {@code sources}, then the answer as {@code delta} events, then {@code complete}.
 * Without answer verification the text arrives in as many {@code delta} events as the model writes it in; with verification the
 * answer is held back until it was checked, a {@code verification} event comes first, and the text follows in one {@code delta}.
 */
@RestController
@RequestMapping("/api/v1/crates/{crateId}/answers")
public class AnswerApiController {
  private final AnswerService answers;
  private final CrateAccessService access;
  private tech.wenisch.contextcrate.feedback.FeedbackService feedback;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setFeedback(tech.wenisch.contextcrate.feedback.FeedbackService feedback) { this.feedback = feedback; }

  private tech.wenisch.contextcrate.role.UsageGuard usage;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setUsage(tech.wenisch.contextcrate.role.UsageGuard usage) { this.usage = usage; }

  public AnswerApiController(AnswerService answers, CrateAccessService access) { this.answers = answers; this.access = access; }

  @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.TEXT_EVENT_STREAM_VALUE)
  public ResponseEntity<SseEmitter> answer(@PathVariable UUID crateId, @RequestBody AnswerService.Request request) throws Exception {
    access.require(crateId, CrateMember.Role.VIEWER);
    if (!answers.available(crateId)) return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
    var ticket = tech.wenisch.contextcrate.role.UsageGuard.open(usage, crateId);
    try {
      ticket.countAnswer();
      return stream(crateId, request, ticket);
    } catch (Exception e) {
      ticket.close();
      throw e;
    }
  }

  /** @param ticket closed when the last byte is sent, also when the client left */
  private ResponseEntity<SseEmitter> stream(UUID crateId, AnswerService.Request request, tech.wenisch.contextcrate.role.UsageGuard.Ticket ticket) throws Exception {
    var prepared = answers.prepare(request.withCrate(crateId));
    var stream = new SseStream();
    // Built here: the answer is produced on another thread, where the request is no longer available.
    final String feedbackBase = feedback == null ? null : feedback.baseUrl();
    stream.send("sources", prepared.structuredSources() ? prepared.sources() : List.of());
    CompletableFuture.runAsync(
        () -> {
          try (var ignoredCrate = tech.wenisch.contextcrate.config.CrateContext.use(crateId)) {
            stream.startKeepAlive();
            tech.wenisch.contextcrate.feedback.FeedbackService.Ticket rating = null;
            if (prepared.strictGrounding() && !prepared.hasContext()) {
              answers.declined(prepared);
              stream.send("delta", Map.of("text", AnswerService.NO_ANSWER));
            } else {
              // Each piece goes out as the model writes it, when nothing needs the whole answer first.
              var result = answers.generate(prepared, piece -> stream.sendOrCancel("delta", Map.of("text", piece)));
              if (!result.streamed()) {
                if (result.verificationStatus() != null) stream.send("verification", Map.of("status", result.verificationStatus()));
                stream.send("delta", Map.of("text", result.rendered()));
              }
              if (feedback != null)
                rating = feedback.open(prepared, result.text(), tech.wenisch.contextcrate.domain.AnswerFeedback.Channel.UI, feedbackBase).orElse(null);
            }
            var complete = new LinkedHashMap<String, Object>();
            complete.put("sourcesAvailable", !prepared.sources().isEmpty());
            if (rating != null) {
              complete.put("feedbackToken", rating.token());
              if (rating.url() != null) complete.put("feedbackUrl", rating.url());
              complete.put("feedbackExpiresAt", rating.expiresAt().toString());
            }
            stream.send("complete", complete);
            stream.complete();
          } catch (AnswerCancelledException clientLeft) {
            // Nobody is reading: the request to the model was closed, and there is no answer to rate or evaluate.
            stream.complete();
          } catch (Exception e) {
            stream.send("error", Map.of("error", "Answer generation failed"));
            stream.completeWithError(e);
          } finally {
            ticket.close();
            stream.stop();
          }
        });
    return stream.response();
  }
}
