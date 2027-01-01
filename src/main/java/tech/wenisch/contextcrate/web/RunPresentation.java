package tech.wenisch.contextcrate.web;

import static tech.wenisch.contextcrate.domain.PipelineTypes.*;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import tech.wenisch.contextcrate.domain.PipelineWorkItem;

/** Plain words and totals for the run page, so it does not show internal enum names. */
final class RunPresentation {
  private RunPresentation() {}

  record Stage(String label, long done, long open, long failed) {}

  static Map<String, String> stageLabels() {
    Map<String, String> labels = new LinkedHashMap<>();
    labels.put("WEB_FETCH", "Fetch page");
    labels.put("GIT_FETCH", "Read repository");
    labels.put("OBJECT_FETCH", "Read bucket");
    labels.put("NEXTCLOUD_FETCH", "Read Nextcloud");
    labels.put("BROWSER_FETCH", "Render page");
    labels.put("PARSE", "Parse");
    labels.put("DISCOVERY", "Discover links");
    labels.put("EXTRACT", "Extract");
    labels.put("INDEX", "Index");
    labels.put("IMAGE_DESCRIBE", "Describe image");
    labels.put("EVALUATE", "Evaluate answer");
    labels.put("MEMORY_READ", "Read memory entry");
    return labels;
  }

  static Map<String, String> statusLabels() {
    Map<String, String> labels = new LinkedHashMap<>();
    labels.put("PENDING", "Waiting");
    labels.put("PROCESSING", "Working");
    labels.put("RETRY_WAITING", "Retrying");
    labels.put("COMPLETED", "Done");
    labels.put("FAILED", "Failed");
    labels.put("CANCELLED", "Cancelled");
    labels.put("DEAD_LETTERED", "Gave up");
    return labels;
  }

  private static boolean broken(PipelineWorkItem item) {
    return item.getStatus() == WorkStatus.FAILED || item.getStatus() == WorkStatus.DEAD_LETTERED;
  }

  /** One entry per stage that has work, in pipeline order. */
  static List<Stage> stages(List<PipelineWorkItem> work) {
    List<Stage> result = new ArrayList<>();
    for (WorkStage stage : WorkStage.values()) {
      var items = work.stream().filter(item -> item.getStage() == stage).toList();
      if (items.isEmpty()) continue;
      long done = items.stream().filter(item -> item.getStatus() == WorkStatus.COMPLETED).count();
      long failed = items.stream().filter(RunPresentation::broken).count();
      long open = items.stream().filter(item -> item.getStatus() == WorkStatus.PENDING
          || item.getStatus() == WorkStatus.PROCESSING
          || item.getStatus() == WorkStatus.RETRY_WAITING).count();
      result.add(new Stage(stageLabels().getOrDefault(stage.name(), stage.name()), done, open, failed));
    }
    return result;
  }

  /** The most recent error of work that did not succeed, or null. */
  static String failure(List<PipelineWorkItem> work) {
    return work.stream().filter(RunPresentation::broken).map(PipelineWorkItem::getLastError)
        .filter(error -> error != null && !error.isBlank()).findFirst().orElse(null);
  }

  static String duration(Instant started, Instant finished) {
    long seconds = Math.max(0, Duration.between(started, finished == null ? Instant.now() : finished).toSeconds());
    if (seconds < 60) return seconds + " s";
    if (seconds < 3600) return seconds / 60 + " min " + seconds % 60 + " s";
    return seconds / 3600 + " h " + seconds % 3600 / 60 + " min";
  }
}
