package tech.wenisch.contextcrate.files;

import static tech.wenisch.contextcrate.domain.PipelineTypes.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Function;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tech.wenisch.contextcrate.answer.RagSettingsService;
import tech.wenisch.contextcrate.domain.*;
import tech.wenisch.contextcrate.index.SearchIndex;
import tech.wenisch.contextcrate.queue.*;
import tech.wenisch.contextcrate.repository.*;
import tech.wenisch.contextcrate.service.IngestionService;
import tech.wenisch.contextcrate.service.chunking.ImageFilter;
import tech.wenisch.contextcrate.storage.ArtifactStore;
import tech.wenisch.contextcrate.util.PathGlobs;

/**
 * What the connectors that deliver files share. Each file is stored in a transaction of its own, so that a
 * large source neither holds one for the whole run nor starts over after a failure.
 */
@Service
public class FileIngestion {
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(FileIngestion.class);
  /** Listings are kept in memory, so they have an end; far above the file limit of a job. */
  public static final int MAX_LISTED = 1_000_000;

  /**
   * @param locator what the source calls the file; the parser takes the file name from it
   * @param relativePath path below the folder of the source, which the job's patterns are matched against
   * @param uri identity of the document
   */
  public record RemoteFile(String locator, String relativePath, String uri, long size) {}

  /** What the ingestion job selects. */
  public record Selection(List<String> includePatterns, List<String> excludePatterns, int maxFiles,
      long maxFileBytes, List<FileType> excludedTypes) {}

  @FunctionalInterface
  public interface Download {
    InputStream open(RemoteFile file) throws Exception;
  }

  private final SourceItemRepository items;
  private final AcquisitionRecordRepository acquisitions;
  private final IngestionRunRepository runs;
  private final NormalizedDocumentRepository documents;
  private final ArtifactStore artifacts;
  private final PipelineQueue queue;
  private final SearchIndex index;
  private final RagSettingsService ragSettings;
  private final TransactionTemplate transaction;

  public FileIngestion(SourceItemRepository items, AcquisitionRecordRepository acquisitions,
      IngestionRunRepository runs, NormalizedDocumentRepository documents, ArtifactStore artifacts,
      PipelineQueue queue, SearchIndex index, RagSettingsService ragSettings,
      PlatformTransactionManager transactions) {
    this.items = items;
    this.acquisitions = acquisitions;
    this.runs = runs;
    this.documents = documents;
    this.artifacts = artifacts;
    this.queue = queue;
    this.index = index;
    this.ragSettings = ragSettings;
    this.transaction = new TransactionTemplate(transactions);
  }

  public boolean cancelled(IngestionRun run) {
    return runs.findById(run.getId()).map(r -> r.getStatus() != RunStatus.RUNNING).orElse(true);
  }

  /**
   * Documents whose file is gone leave the search. {@code present} has to be the identity of every file of a
   * complete listing, not only of those the job selects: two jobs with different patterns must not remove
   * each other's documents.
   */
  public void removeVanished(IngestionRun run, Set<String> present) throws IOException, InterruptedException {
    for (var document : documents.findByCrateIdAndSourceIdAndCurrentVersionTrue(run.getCrateId(), run.getSourceId())) {
      if (present.contains(document.getIdentityUri())) continue;
      // Index first: if that fails the document stays current and the next attempt removes it.
      index.delete(run.getCrateId(), document.getId());
      transaction.executeWithoutResult(status -> {
        document.supersede();
        documents.save(document);
      });
    }
  }

  /** @param explain turns a download failure into what the run page shows */
  public void ingest(IngestionRun run, Iterable<RemoteFile> files, Selection selection, Download download,
      Function<Exception, String> explain) {
    var rag = ragSettings.current(run.getCrateId());
    int accepted = 0;
    for (RemoteFile file : files) {
      if (accepted >= selection.maxFiles()) break;
      String relative = file.relativePath();
      if (relative.isEmpty() || relative.endsWith("/")) continue; // folder markers
      if (!PathGlobs.included(relative, selection.includePatterns(), selection.excludePatterns())) continue;
      if (selection.excludedTypes().contains(FileType.of(relative))) continue;
      // A cancelled run stops downloading.
      if (cancelled(run)) return;
      if (items.findByRunIdAndSourceUri(run.getId(), file.uri()).isPresent()) {
        accepted++; // done by an earlier attempt
        continue;
      }
      boolean image = rag.isImageIndexingEnabled() && ImageFilter.isImagePath(relative);
      long limit = image ? Math.max(selection.maxFileBytes(), rag.getImageMaxBytes()) : selection.maxFileBytes();
      if (file.size() == 0) continue;
      try {
        if (file.size() > limit) {
          skip(run, file, "Larger than the file size limit of " + limit + " bytes");
          continue;
        }
        long started = System.nanoTime();
        byte[] bytes;
        try (var body = download.open(file)) {
          bytes = body.readNBytes(Math.toIntExact(Math.min(limit + 1, Integer.MAX_VALUE - 8)));
        }
        if (bytes.length > limit) {
          skip(run, file, "Larger than the file size limit of " + limit + " bytes");
          continue;
        }
        if (bytes.length == 0) continue;
        String type = contentType(relative, image, bytes);
        if (type == null) {
          skip(run, file, "Not a supported file type");
          continue;
        }
        store(run, file, type, bytes, limit, (System.nanoTime() - started) / 1_000_000);
        accepted++;
      } catch (Exception e) {
        var refused = tech.wenisch.contextcrate.role.LimitExceededException.in(e);
        if (refused != null) {
          // The storage is full: every further file would be refused as well.
          skip(run, file, refused.getMessage());
          transaction.executeWithoutResult(status -> runs.findById(run.getId()).ifPresent(r -> {
            r.stop(refused.getMessage());
            runs.save(r);
          }));
          return;
        }
        // One bad file must not fail the whole fetch.
        String reason = explain.apply(e);
        log.warn("Skipping file {}: {}", file.uri(), reason);
        skip(run, file, reason);
      }
    }
  }

  private void store(IngestionRun run, RemoteFile file, String type, byte[] bytes, long limit, long millis)
      throws IOException {
    UUID itemId = stable("file-item:" + run.getId() + ":" + file.uri());
    UUID acquisitionId = stable("file-acquisition:" + run.getId() + ":" + file.uri());
    var saved = artifacts.put("crates/" + run.getCrateId() + "/runs/" + run.getId() + "/" + acquisitionId + ".obj",
        new ByteArrayInputStream(bytes), limit);
    transaction.executeWithoutResult(status -> {
      AcquisitionRecord record = record(run, itemId, acquisitionId, file, FrontierStatus.FETCHED);
      record.success(file.uri(), 200, type, "UTF-8", saved.key(), saved.sha256(), saved.length(), millis);
      acquisitions.save(record);
      queue.publish(PipelineMessage.create(run.getCrateId(), WorkStage.PARSE,
          IngestionService.payload(run.getCrateId(), run.getId(), acquisitionId), run.getId(),
          run.getCrateId() + ":parse:" + acquisitionId, 50));
    });
  }

  private void skip(IngestionRun run, RemoteFile file, String reason) {
    UUID itemId = stable("file-item:" + run.getId() + ":" + file.uri());
    UUID acquisitionId = stable("file-acquisition:" + run.getId() + ":" + file.uri());
    transaction.executeWithoutResult(status -> {
      AcquisitionRecord record = record(run, itemId, acquisitionId, file, FrontierStatus.FAILED);
      record.failure(FetchOutcome.FAILED, reason.length() > 500 ? reason.substring(0, 500) : reason);
      acquisitions.save(record);
    });
  }

  private AcquisitionRecord record(IngestionRun run, UUID itemId, UUID acquisitionId, RemoteFile file,
      FrontierStatus state) {
    SourceItem item = new SourceItem(itemId, run.getId(), file.locator(), file.uri(), 1);
    item.assignCrate(run.getCrateId());
    item.status(state);
    items.save(item);
    AcquisitionRecord record = new AcquisitionRecord(acquisitionId, run.getId(), itemId, file.locator());
    record.assignCrate(run.getCrateId());
    return record;
  }

  /** The type the parser goes by, or {@code null} for a file that cannot be read. */
  static String contentType(String path, boolean image, byte[] bytes) {
    String lower = path.toLowerCase(Locale.ROOT);
    String extension = lower.substring(lower.lastIndexOf('.') + 1);
    if (image) return "image/" + switch (extension) {
      case "svg" -> "svg+xml";
      case "jpg" -> "jpeg";
      default -> extension;
    };
    switch (extension) {
      case "pdf" -> { return "application/pdf"; }
      case "docx" -> { return "application/vnd.openxmlformats-officedocument.wordprocessingml.document"; }
      case "xlsx" -> { return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"; }
      case "pptx" -> { return "application/vnd.openxmlformats-officedocument.presentationml.presentation"; }
      case "doc" -> { return "application/msword"; }
      case "xls" -> { return "application/vnd.ms-excel"; }
      case "ppt" -> { return "application/vnd.ms-powerpoint"; }
      default -> {}
    }
    if (binary(bytes)) return null;
    return switch (extension) {
      case "md", "markdown" -> "text/markdown; charset=UTF-8";
      case "html", "htm", "xhtml" -> "text/html; charset=UTF-8";
      case "txt" -> "text/plain; charset=UTF-8";
      default -> "text/x-source; charset=UTF-8";
    };
  }

  private static boolean binary(byte[] bytes) {
    for (int i = 0; i < Math.min(bytes.length, 8192); i++) if (bytes[i] == 0) return true;
    return new String(bytes, StandardCharsets.UTF_8).indexOf('�') >= 0;
  }

  private static UUID stable(String value) {
    return UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8));
  }
}
