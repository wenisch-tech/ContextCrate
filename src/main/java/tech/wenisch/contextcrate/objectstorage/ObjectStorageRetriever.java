package tech.wenisch.contextcrate.objectstorage;

import static tech.wenisch.contextcrate.domain.PipelineTypes.*;

import java.util.*;
import org.springframework.stereotype.Service;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;
import tech.wenisch.contextcrate.backend.EndpointGuard;
import tech.wenisch.contextcrate.domain.*;
import tech.wenisch.contextcrate.files.FileIngestion;
import tech.wenisch.contextcrate.repository.*;
import tech.wenisch.contextcrate.service.IngestionService;
import tech.wenisch.contextcrate.service.PipelinePayload;
import tech.wenisch.contextcrate.storage.S3ArtifactStore;

/** Reads the objects below the prefix of a bucket. */
@Service
public class ObjectStorageRetriever {
  private static final int TIMEOUT_SECONDS = 120;

  private final SourceItemRepository items;
  private final IngestionRunRepository runs;
  private final IngestionService ingestion;
  private final EndpointGuard guard;
  private final FileIngestion files;

  public ObjectStorageRetriever(SourceItemRepository items, IngestionRunRepository runs,
      IngestionService ingestion, EndpointGuard guard, FileIngestion files) {
    this.items = items;
    this.runs = runs;
    this.ingestion = ingestion;
    this.guard = guard;
    this.files = files;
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
        List<FileIngestion.RemoteFile> listed = list(client, source);
        // Only now that the listing is complete is it known what no longer exists.
        files.removeVanished(run, listed.stream().map(FileIngestion.RemoteFile::uri)
            .collect(java.util.stream.Collectors.toSet()));
        files.ingest(run, listed, new FileIngestion.Selection(config.includePatterns(),
                config.excludePatterns(), config.maxFiles(), config.maxFileBytes(), config.excludedTypes()),
            file -> client.getObject(b -> b.bucket(source.bucket()).key(file.locator())),
            ObjectStorageRetriever::explain);
      }
      root.status(FrontierStatus.FETCHED);
      items.save(root);
    } catch (Exception e) {
      root.status(FrontierStatus.FAILED);
      items.save(root);
      throw new IllegalStateException("Object storage acquisition failed: " + explain(e), e);
    }
  }

  private static List<FileIngestion.RemoteFile> list(S3Client client, SourceConfiguration.ObjectStorage source) {
    List<FileIngestion.RemoteFile> found = new ArrayList<>();
    var pages = client.listObjectsV2Paginator(b -> b.bucket(source.bucket()).prefix(source.prefix()));
    for (var object : pages.contents()) {
      String key = object.key();
      found.add(new FileIngestion.RemoteFile(key, key.substring(source.prefix().length()),
          uri(source.bucket(), key), object.size()));
      if (found.size() > FileIngestion.MAX_LISTED)
        throw new IllegalStateException(
            "More than " + FileIngestion.MAX_LISTED + " objects. Narrow the source with a prefix.");
    }
    found.sort(Comparator.comparing(FileIngestion.RemoteFile::locator));
    return found;
  }

  static String uri(String bucket, String key) {
    return "s3://" + bucket + "/" + key;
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
