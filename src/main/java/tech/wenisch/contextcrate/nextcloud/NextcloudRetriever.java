package tech.wenisch.contextcrate.nextcloud;

import static tech.wenisch.contextcrate.domain.PipelineTypes.*;

import java.io.IOException;
import java.util.*;
import org.springframework.stereotype.Service;
import tech.wenisch.contextcrate.backend.EndpointGuard;
import tech.wenisch.contextcrate.domain.*;
import tech.wenisch.contextcrate.files.FileIngestion;
import tech.wenisch.contextcrate.repository.*;
import tech.wenisch.contextcrate.service.IngestionService;
import tech.wenisch.contextcrate.service.PipelinePayload;
import tech.wenisch.contextcrate.service.SourceConfigurationCodec;

/** Reads a folder of a Nextcloud and everything below it. */
@Service
public class NextcloudRetriever {
  private final SourceItemRepository items;
  private final IngestionRunRepository runs;
  private final SourceRepository sources;
  private final SourceConfigurationCodec codec;
  private final IngestionService ingestion;
  private final EndpointGuard guard;
  private final FileIngestion files;

  public NextcloudRetriever(SourceItemRepository items, IngestionRunRepository runs, SourceRepository sources,
      SourceConfigurationCodec codec, IngestionService ingestion, EndpointGuard guard, FileIngestion files) {
    this.items = items;
    this.runs = runs;
    this.sources = sources;
    this.codec = codec;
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

    var config = ingestion.jobConfiguration(run).nextcloud();
    try {
      var source = withPassword(run, ingestion.sourceConfiguration(run).nextcloud());
      guard.check(source.url(), false);
      try (var client = new NextcloudClient(source)) {
        List<FileIngestion.RemoteFile> listed = list(client, run, source.folder());
        if (listed != null) {
          // Only now that every folder has been listed is it known what no longer exists.
          files.removeVanished(run, listed.stream().map(FileIngestion.RemoteFile::uri)
              .collect(java.util.stream.Collectors.toSet()));
          files.ingest(run, listed, new FileIngestion.Selection(config.includePatterns(),
                  config.excludePatterns(), config.maxFiles(), config.maxFileBytes(), config.excludedTypes()),
              file -> client.open(file.locator()), NextcloudRetriever::explain);
        }
      }
      root.status(FrontierStatus.FETCHED);
      items.save(root);
    } catch (Exception e) {
      root.status(FrontierStatus.FAILED);
      items.save(root);
      throw new IllegalStateException("Nextcloud acquisition failed: " + explain(e), e);
    }
  }

  /** Runs do not keep the password; it is read from the source, if that still has the same server and user. */
  private SourceConfiguration.Nextcloud withPassword(IngestionRun run, SourceConfiguration.Nextcloud snapshot) {
    Source source = sources.findById(run.getSourceId()).orElseThrow();
    var current = codec.read(source.getConfigurationJson(), source.getConnectorType()).nextcloud();
    if (!snapshot.sameLogin(current))
      throw new IllegalStateException("The server or user of the source changed: start a new run");
    if (current.password() == null)
      throw new IllegalStateException("Enter the app password in the source settings");
    return snapshot.withPassword(current.password());
  }

  /** Every file below the folder, or {@code null} when the run was cancelled on the way. */
  private List<FileIngestion.RemoteFile> list(NextcloudClient client, IngestionRun run, String folder)
      throws IOException, InterruptedException {
    List<FileIngestion.RemoteFile> found = new ArrayList<>();
    Deque<String> pending = new ArrayDeque<>(List.of(folder));
    int below = folder.isEmpty() ? 0 : folder.length() + 1;
    int folders = 0;
    while (!pending.isEmpty()) {
      if (files.cancelled(run)) return null;
      // A folder that cannot be listed fails the run: a partial listing would look like deleted files.
      for (var entry : client.list(pending.removeFirst())) {
        if (entry.directory()) {
          pending.add(entry.path());
          folders++;
        } else {
          found.add(new FileIngestion.RemoteFile(entry.path(), entry.path().substring(below),
              client.fileUrl(entry.path()), entry.size()));
        }
        if (found.size() + folders > FileIngestion.MAX_LISTED)
          throw new IllegalStateException(
              "More than " + FileIngestion.MAX_LISTED + " files and folders. Choose a smaller folder.");
      }
    }
    found.sort(Comparator.comparing(FileIngestion.RemoteFile::locator));
    return found;
  }

  private static String explain(Exception e) {
    String message = e.getMessage();
    if (message == null || message.isBlank()) return e.getClass().getSimpleName();
    return message.length() > 500 ? message.substring(0, 500) : message;
  }
}
