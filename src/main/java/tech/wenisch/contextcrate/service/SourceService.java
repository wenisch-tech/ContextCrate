package tech.wenisch.contextcrate.service;

import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tech.wenisch.contextcrate.domain.*;
import tech.wenisch.contextcrate.repository.*;

@Service
public class SourceService {
  private final SourceRepository sources;
  private final IngestionJobRepository jobs;
  private final NormalizedDocumentRepository documents;
  private final IngestionRunRepository runs;
  private final SourceConfigurationCodec codec;
  private final AuditLogRepository audits;

  public SourceService(SourceRepository sources, IngestionJobRepository jobs,
      NormalizedDocumentRepository documents, IngestionRunRepository runs,
      SourceConfigurationCodec codec, AuditLogRepository audits) {
    this.sources = sources;
    this.jobs = jobs;
    this.documents = documents;
    this.runs = runs;
    this.codec = codec;
    this.audits = audits;
  }

  private CrateRepository crates;
  private tech.wenisch.contextcrate.backend.EndpointGuard guard;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setGuard(tech.wenisch.contextcrate.backend.EndpointGuard guard) {
    this.guard = guard;
  }

  /** The server calls the endpoint of a bucket or Nextcloud, so private networks are refused unless allowed. */
  private void checkEndpoint(SourceConfiguration config) {
    if (guard == null) return;
    if (config.objectStorage() != null && !config.objectStorage().endpoint().isEmpty())
      guard.check(config.objectStorage().endpoint(), false);
    if (config.nextcloud() != null) guard.check(config.nextcloud().url(), false);
  }

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setCrates(CrateRepository crates) {
    this.crates = crates;
  }

  private tech.wenisch.contextcrate.role.PermissionService permissions;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setPermissions(tech.wenisch.contextcrate.role.PermissionService permissions) { this.permissions = permissions; }

  @Transactional
  public Source create(UUID crateId, String name, String description, ConnectorType type,
      SourceConfiguration config) {
    if (type.internal()) throw new IllegalArgumentException("connector type " + type + " is internal");
    if (crates != null && crates.findById(crateId).map(crate -> crate.getKind() == Crate.Kind.MEMORY).orElse(false))
      throw new IllegalStateException("A memory crate has no document sources");
    requireRoom(crateId, type);
    validate(type, config);
    checkEndpoint(config);
    Source value = sources.save(new Source(UUID.randomUUID(), crateId, name, description, type,
        codec.write(config)));
    audits.save(new AuditLog(crateId, actor(), "SOURCE_CREATED", value.getId().toString(),
        "Created " + type + " source " + name));
    return value;
  }

  private void requireRoom(UUID crateId, ConnectorType type) {
    if (permissions == null) return;
    var allowed = permissions.forCrate(crateId);
    if (!allowed.allowsConnector(type)) throw tech.wenisch.contextcrate.role.LimitExceededException.notAllowed("Your role does not allow sources of the type " + type);
    if (allowed.limit(tech.wenisch.contextcrate.role.Limit.SOURCES) == 0) return;
    permissions.lockCrate(crateId);
    allowed.requireRoom(tech.wenisch.contextcrate.role.Limit.SOURCES, list(crateId).size());
  }

  @Transactional
  public Source update(UUID crateId, UUID id, String name, String description,
      SourceConfiguration submitted,
      boolean enabled) {
    Source source = require(crateId, id);
    submitted = retainPassword(source, submitted);
    validate(source.getConnectorType(), submitted);
    checkEndpoint(submitted);
    source.update(name, description, codec.write(submitted), enabled);
    return sources.save(source);
  }

  /** A blank password field keeps the stored one, as long as it still goes to the same server and user. */
  private SourceConfiguration retainPassword(Source source, SourceConfiguration submitted) {
    if (source.getConnectorType() != ConnectorType.NEXTCLOUD || submitted == null
        || submitted.nextcloud() == null || submitted.nextcloud().password() != null) return submitted;
    var stored = codec.read(source.getConfigurationJson(), source.getConnectorType()).nextcloud();
    return submitted.nextcloud().sameLogin(stored)
        ? SourceConfiguration.nextcloud(submitted.nextcloud().withPassword(stored.password())) : submitted;
  }

  @Transactional
  public Source setEnabled(UUID crateId, UUID id, boolean enabled) {
    Source source = require(crateId, id);
    source.update(source.getName(), source.getDescription(), source.getConfigurationJson(), enabled);
    return sources.save(source);
  }

  public List<Source> list(UUID crateId) {
    return sources.findByCrateIdOrderByCreatedAtDesc(crateId).stream().filter(s -> !s.getConnectorType().internal()).toList();
  }

  public Source require(UUID crateId, UUID id) {
    return sources.findByIdAndCrateId(id, crateId).orElseThrow();
  }

  public long jobCount(UUID sourceId) {
    return jobs.countBySourceId(sourceId);
  }

  @Transactional(readOnly = true)
  public List<SourceSummary> summaries(UUID crateId) {
    List<Source> values = list(crateId);
    if (values.isEmpty()) return List.of();
    List<UUID> ids = values.stream().map(Source::getId).toList();
    Map<UUID, Long> jobCounts = jobs.countBySource(crateId, ids).stream()
        .collect(java.util.stream.Collectors.toMap(IngestionJobRepository.SourceJobCount::getSourceId,
            IngestionJobRepository.SourceJobCount::getJobs));
    Map<UUID, NormalizedDocumentRepository.SourceContentCount> content = documents
        .countCurrentContentBySource(crateId, ids).stream().collect(java.util.stream.Collectors.toMap(
            NormalizedDocumentRepository.SourceContentCount::getSourceId, value -> value));
    Map<UUID, IngestionRun> latestRuns = runs.findLatestBySourceIdIn(crateId, ids).stream()
        .collect(java.util.stream.Collectors.toMap(IngestionRun::getSourceId, value -> value,
            (first, ignored) -> first));
    return values.stream().map(source -> {
      var counts = content.get(source.getId());
      return new SourceSummary(source, jobCounts.getOrDefault(source.getId(), 0L),
          counts == null ? 0 : counts.getDocuments(), counts == null ? 0 : counts.getChunks(),
          latestRuns.get(source.getId()));
    }).toList();
  }

  public record SourceSummary(Source source, long jobs, long documents, long chunks,
      IngestionRun latestRun) {}

  private static void validate(ConnectorType type, SourceConfiguration config) {
    if (config == null) throw new IllegalArgumentException("configuration is required");
    if (type == ConnectorType.GIT) {
      if (config.git() == null) throw new IllegalArgumentException("git configuration is required");
    } else if (type == ConnectorType.S3) {
      if (config.objectStorage() == null || config.objectStorage().bucket().isEmpty())
        throw new IllegalArgumentException("A bucket name is required");
      String endpoint = config.objectStorage().endpoint();
      if (!endpoint.isEmpty() && !endpoint.matches("(?i)^https?://[^@\\s]+$"))
        throw new IllegalArgumentException("The endpoint has to be an http(s) URL without credentials");
    } else if (type == ConnectorType.NEXTCLOUD) {
      var nextcloud = config.nextcloud();
      if (nextcloud == null || !nextcloud.url().matches("(?i)^https?://[^@\\s]+$"))
        throw new IllegalArgumentException("Enter the Nextcloud URL, such as https://cloud.example.com");
      if (nextcloud.username().isEmpty() || nextcloud.password() == null)
        throw new IllegalArgumentException("Enter the user name and an app password");
      if (java.util.Arrays.asList(nextcloud.folder().split("/")).contains(".."))
        throw new IllegalArgumentException("The folder must not contain ..");
    } else {
      if (config.website() == null)
        throw new IllegalArgumentException("HTTPS configuration is required");
    }
  }

  private static String actor() {
    var authentication = org.springframework.security.core.context.SecurityContextHolder.getContext()
        .getAuthentication();
    return authentication == null ? "system" : authentication.getName();
  }
}
