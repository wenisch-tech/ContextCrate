package tech.wenisch.contextcrate.objectstorage;

import static tech.wenisch.contextcrate.domain.PipelineTypes.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;
import tech.wenisch.contextcrate.answer.RagSettingsService;
import tech.wenisch.contextcrate.backend.EndpointGuard;
import tech.wenisch.contextcrate.domain.*;
import tech.wenisch.contextcrate.index.SearchIndex;
import tech.wenisch.contextcrate.queue.*;
import tech.wenisch.contextcrate.repository.*;
import tech.wenisch.contextcrate.service.IngestionService;
import tech.wenisch.contextcrate.service.PipelinePayload;
import tech.wenisch.contextcrate.service.chunking.ImageFilter;
import tech.wenisch.contextcrate.storage.ArtifactStore;
import tech.wenisch.contextcrate.storage.S3ArtifactStore;
import tech.wenisch.contextcrate.util.PathGlobs;

/**
 * Reads the objects below the prefix of a bucket. Each object is stored in a transaction of its own,
 * so that a large bucket neither holds one for the whole run nor starts over after a failure.
 */
@Service
public class ObjectStorageRetriever {
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ObjectStorageRetriever.class);
  private static final int TIMEOUT_SECONDS = 120;
  /** Listing is kept in memory, so it has an end; far above the file limit of a job. */
  static final int MAX_LISTED = 1_000_000;

  private final SourceItemRepository items;
  private final AcquisitionRecordRepository acquisitions;
  private final IngestionRunRepository runs;
  private final NormalizedDocumentRepository documents;
  private final ArtifactStore artifacts;
  private final PipelineQueue queue;
  private final IngestionService ingestion;
  private final EndpointGuard guard;
  private final SearchIndex index;
  private final RagSettingsService ragSettings;
  private final TransactionTemplate transaction;

  public ObjectStorageRetriever(SourceItemRepository items, AcquisitionRecordRepository acquisitions,
      IngestionRunRepository runs, NormalizedDocumentRepository documents, ArtifactStore artifacts,
      PipelineQueue queue, IngestionService ingestion, EndpointGuard guard, SearchIndex index,
      RagSettingsService ragSettings, PlatformTransactionManager transactions) {
    this.items = items;
    this.acquisitions = acquisitions;
    this.runs = runs;
    this.documents = documents;
    this.artifacts = artifacts;
    this.queue = queue;
    this.ingestion = ingestion;
    this.guard = guard;
    this.index = index;
    this.ragSettings = ragSettings;
    this.transaction = new TransactionTemplate(transactions);
  }

  public void fetch(PipelinePayload payload) throws Exception {
    SourceItem root = items.findById(payload.entityId()).orElseThrow();
    IngestionRun run = runs.findById(payload.runId()).orElseThrow();
    if (payload.crateId() != null && (!payload.crateId().equals(run.getCrateId())
        || !payload.crateId().equals(root.getCrateId())))
      throw new IllegalArgumentException("Pipeline message crosses crate boundary");
    if (run.getStatus() != RunStatus.RUNNING) return;

    var source = ingestion.sourceConfiguration(run).objectStorage();
    var config = ingestion.jobConfiguration(run).objectStorage();
    try {
      if (!source.endpoint().isEmpty()) guard.check(source.endpoint(), false);
      var s3 = new CrateBackendSettings.S3Config(source.endpoint(), source.region(), source.bucket(),
          source.prefix(), config.accessKey(), config.secretKey(), source.pathStyle(),
          config.trustAllCertificates());
      try (S3Client client = S3ArtifactStore.client(s3, TIMEOUT_SECONDS)) {
        SortedMap<String, Long> listed = list(client, source);
        // Only now that the listing is complete is it known what no longer exists.
        removeVanished(run, source, listed.keySet());
        ingest(client, run, source, config, listed);
      }
      root.status(FrontierStatus.FETCHED);
      items.save(root);
    } catch (Exception e) {
      root.status(FrontierStatus.FAILED);
      items.save(root);
      throw new IllegalStateException("Object storage acquisition failed: " + explain(e), e);
    }
  }

  private static SortedMap<String, Long> list(S3Client client, SourceConfiguration.ObjectStorage source) {
    SortedMap<String, Long> keys = new TreeMap<>();
    var pages = client.listObjectsV2Paginator(b -> b.bucket(source.bucket()).prefix(source.prefix()));
    for (var object : pages.contents()) {
      keys.put(object.key(), object.size());
      if (keys.size() > MAX_LISTED)
        throw new IllegalStateException("More than " + MAX_LISTED + " objects. Narrow the source with a prefix.");
    }
    return keys;
  }

  /**
   * Documents whose object is gone leave the search. The comparison is with every listed key, not the
   * ones the job selects: two jobs with different patterns must not remove each other's documents.
   */
  private void removeVanished(IngestionRun run, SourceConfiguration.ObjectStorage source, Set<String> keys)
      throws IOException, InterruptedException {
    Set<String> present = new HashSet<>();
    for (String key : keys) present.add(uri(source.bucket(), key));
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

  private void ingest(S3Client client, IngestionRun run, SourceConfiguration.ObjectStorage source,
      IngestionConfiguration.ObjectStorage config, SortedMap<String, Long> listed) {
    var rag = ragSettings.current(run.getCrateId());
    int accepted = 0;
    for (var object : listed.entrySet()) {
      if (accepted >= config.maxFiles()) break;
      String key = object.getKey();
      String relative = key.substring(source.prefix().length());
      if (relative.isEmpty() || relative.endsWith("/")) continue; // folder markers
      if (!PathGlobs.included(relative, config.includePatterns(), config.excludePatterns())) continue;
      // A cancelled run stops downloading.
      if (runs.findById(run.getId()).map(r -> r.getStatus() != RunStatus.RUNNING).orElse(true)) return;
      String uri = uri(source.bucket(), key);
      if (items.findByRunIdAndSourceUri(run.getId(), uri).isPresent()) {
        accepted++; // done by an earlier attempt
        continue;
      }
      boolean image = rag.isImageIndexingEnabled() && ImageFilter.isImagePath(relative);
      long limit = image ? Math.max(config.maxFileBytes(), rag.getImageMaxBytes()) : config.maxFileBytes();
      if (object.getValue() < 1) continue;
      try {
        if (object.getValue() > limit) {
          skip(run, key, uri, "Larger than the file size limit of " + limit + " bytes");
          continue;
        }
        long started = System.nanoTime();
        byte[] bytes;
        try (var body = client.getObject(b -> b.bucket(source.bucket()).key(key))) {
          bytes = body.readNBytes(Math.toIntExact(Math.min(limit + 1, Integer.MAX_VALUE - 8)));
        }
        if (bytes.length > limit) {
          skip(run, key, uri, "Larger than the file size limit of " + limit + " bytes");
          continue;
        }
        String type = contentType(relative, image, bytes);
        if (type == null) {
          skip(run, key, uri, "Not a supported file type");
          continue;
        }
        store(run, key, uri, type, bytes, limit, (System.nanoTime() - started) / 1_000_000);
        accepted++;
      } catch (Exception e) {
        // One bad object must not fail the whole fetch.
        log.warn("Skipping object {}: {}", uri, explain(e));
        skip(run, key, uri, explain(e));
      }
    }
  }

  private void store(IngestionRun run, String key, String uri, String type, byte[] bytes, long limit,
      long millis) throws IOException {
    UUID itemId = stable("s3-item:" + run.getId() + ":" + uri);
    UUID acquisitionId = stable("s3-acquisition:" + run.getId() + ":" + uri);
    var saved = artifacts.put("crates/" + run.getCrateId() + "/runs/" + run.getId() + "/" + acquisitionId + ".obj",
        new ByteArrayInputStream(bytes), limit);
    transaction.executeWithoutResult(status -> {
      AcquisitionRecord record = record(run, itemId, acquisitionId, key, uri, FrontierStatus.FETCHED);
      record.success(uri, 200, type, "UTF-8", saved.key(), saved.sha256(), saved.length(), millis);
      acquisitions.save(record);
      queue.publish(PipelineMessage.create(run.getCrateId(), WorkStage.PARSE,
          IngestionService.payload(run.getCrateId(), run.getId(), acquisitionId), run.getId(),
          run.getCrateId() + ":parse:" + acquisitionId, 50));
    });
  }

  private void skip(IngestionRun run, String key, String uri, String reason) {
    UUID itemId = stable("s3-item:" + run.getId() + ":" + uri);
    UUID acquisitionId = stable("s3-acquisition:" + run.getId() + ":" + uri);
    transaction.executeWithoutResult(status -> {
      AcquisitionRecord record = record(run, itemId, acquisitionId, key, uri, FrontierStatus.FAILED);
      record.failure(FetchOutcome.FAILED, reason.length() > 500 ? reason.substring(0, 500) : reason);
      acquisitions.save(record);
    });
  }

  private AcquisitionRecord record(IngestionRun run, UUID itemId, UUID acquisitionId, String key, String uri,
      FrontierStatus state) {
    SourceItem item = new SourceItem(itemId, run.getId(), key, uri, 1);
    item.assignCrate(run.getCrateId());
    item.status(state);
    items.save(item);
    AcquisitionRecord record = new AcquisitionRecord(acquisitionId, run.getId(), itemId, key);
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

  static String uri(String bucket, String key) {
    return "s3://" + bucket + "/" + key;
  }

  private static UUID stable(String value) {
    return UUID.nameUUIDFromBytes(value.getBytes(StandardCharsets.UTF_8));
  }

  private static String explain(Exception e) {
    if (e instanceof S3Exception s3) return switch (s3.statusCode()) {
      case 301 -> "The bucket is in another region (301)";
      case 401, 403 -> "Access denied (" + s3.statusCode() + "): check the keys and their permissions";
      case 404 -> "The bucket or object does not exist (404)";
      default -> "The storage answered with HTTP " + s3.statusCode()
          // The code (such as InvalidBucketName) says what to change.
          + (s3.awsErrorDetails() == null || s3.awsErrorDetails().errorCode() == null ? ""
              : " " + s3.awsErrorDetails().errorCode());
    };
    String message = e.getMessage();
    if (message == null || message.isBlank()) return e.getClass().getSimpleName();
    return message.length() > 500 ? message.substring(0, 500) : message;
  }
}
