package tech.wenisch.contextcrate.domain;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.List;

public record IngestionConfiguration(
    @Valid CrawlConfiguration webCrawler,
    @Valid Git git,
    @Valid ObjectStorage objectStorage,
    @Valid Nextcloud nextcloud) {

  public static IngestionConfiguration web(CrawlConfiguration configuration) {
    return new IngestionConfiguration(configuration, null, null, null);
  }

  public static IngestionConfiguration git(Git configuration) {
    return new IngestionConfiguration(null, configuration, null, null);
  }

  public static IngestionConfiguration s3(ObjectStorage configuration) {
    return new IngestionConfiguration(null, null, configuration, null);
  }

  public static IngestionConfiguration nextcloud(Nextcloud configuration) {
    return new IngestionConfiguration(null, null, null, configuration);
  }

  public IngestionConfiguration withoutSecrets() {
    if (nextcloud != null) return this; // its login belongs to the source
    if (webCrawler != null) return IngestionConfiguration.web(webCrawler.withoutSecrets());
    if (objectStorage != null) return IngestionConfiguration.s3(objectStorage.withKeys(null, null));
    return new IngestionConfiguration(null, git == null ? null : new Git(git.ref(), git.username(),
        null, git.includePatterns(), git.excludePatterns(), git.maxFiles(), git.maxFileBytes(),
        git.output(), git.trustAllCertificates(), git.excludedTypes()), null, null);
  }

  /** The same configuration leaving these file types out. A website job has no files to choose from. */
  public IngestionConfiguration withExcludedTypes(List<FileType> types) {
    if (git != null)
      return git(new Git(git.ref(), git.username(), git.token(), git.includePatterns(), git.excludePatterns(),
          git.maxFiles(), git.maxFileBytes(), git.output(), git.trustAllCertificates(), types));
    if (objectStorage != null)
      return s3(new ObjectStorage(objectStorage.accessKey(), objectStorage.secretKey(), objectStorage.includePatterns(),
          objectStorage.excludePatterns(), objectStorage.maxFiles(), objectStorage.maxFileBytes(), objectStorage.output(),
          objectStorage.trustAllCertificates(), types));
    if (nextcloud != null)
      return nextcloud(new Nextcloud(nextcloud.includePatterns(), nextcloud.excludePatterns(), nextcloud.maxFiles(),
          nextcloud.maxFileBytes(), nextcloud.output(), types));
    return this;
  }

  public record Git(
      String ref,
      String username,
      String token,
      List<String> includePatterns,
      List<String> excludePatterns,
      @Min(1) @Max(100_000) int maxFiles,
      @Min(1) long maxFileBytes,
      @Valid CrawlConfiguration.Output output,
      boolean trustAllCertificates,
      List<FileType> excludedTypes) {
    public Git(String ref, String username, String token, List<String> includePatterns, List<String> excludePatterns,
        int maxFiles, long maxFileBytes, CrawlConfiguration.Output output, boolean trustAllCertificates) {
      this(ref, username, token, includePatterns, excludePatterns, maxFiles, maxFileBytes, output,
          trustAllCertificates, null);
    }

    public Git {
      excludedTypes = excludedTypes == null ? List.of() : List.copyOf(excludedTypes);
      ref = ref == null ? "" : ref.trim();
      includePatterns = includePatterns == null || includePatterns.isEmpty()
          ? List.of("**") : List.copyOf(includePatterns);
      excludePatterns = excludePatterns == null ? List.of() : List.copyOf(excludePatterns);
      maxFiles = maxFiles < 1 ? 10_000 : maxFiles;
      maxFileBytes = maxFileBytes < 1 ? 1_048_576 : maxFileBytes;
      output = output == null ? CrawlConfiguration.Output.defaults() : output;
    }

    public static Git defaults() {
      return new Git("", null, null, List.of("**"), List.of(), 10_000, 1_048_576,
          CrawlConfiguration.Output.defaults(), false);
    }
  }

  /** Keys left empty mean anonymous access to a public bucket. */
  public record ObjectStorage(
      String accessKey,
      String secretKey,
      List<String> includePatterns,
      List<String> excludePatterns,
      @Min(1) @Max(100_000) int maxFiles,
      @Min(1) long maxFileBytes,
      @Valid CrawlConfiguration.Output output,
      boolean trustAllCertificates,
      List<FileType> excludedTypes) {
    public ObjectStorage(String accessKey, String secretKey, List<String> includePatterns, List<String> excludePatterns,
        int maxFiles, long maxFileBytes, CrawlConfiguration.Output output, boolean trustAllCertificates) {
      this(accessKey, secretKey, includePatterns, excludePatterns, maxFiles, maxFileBytes, output,
          trustAllCertificates, null);
    }

    public ObjectStorage {
      excludedTypes = excludedTypes == null ? List.of() : List.copyOf(excludedTypes);
      accessKey = accessKey == null || accessKey.isBlank() ? null : accessKey.strip();
      secretKey = secretKey == null || secretKey.isBlank() ? null : secretKey.strip();
      includePatterns = includePatterns == null || includePatterns.isEmpty()
          ? List.of("**") : List.copyOf(includePatterns);
      excludePatterns = excludePatterns == null ? List.of() : List.copyOf(excludePatterns);
      maxFiles = maxFiles < 1 ? 10_000 : maxFiles;
      maxFileBytes = maxFileBytes < 1 ? 20_971_520 : maxFileBytes;
      output = output == null ? CrawlConfiguration.Output.defaults() : output;
    }

    public ObjectStorage withKeys(String access, String secret) {
      return new ObjectStorage(access, secret, includePatterns, excludePatterns, maxFiles,
          maxFileBytes, output, trustAllCertificates, excludedTypes);
    }
  }

  public record Nextcloud(
      List<String> includePatterns,
      List<String> excludePatterns,
      @Min(1) @Max(100_000) int maxFiles,
      @Min(1) long maxFileBytes,
      @Valid CrawlConfiguration.Output output,
      List<FileType> excludedTypes) {
    public Nextcloud(List<String> includePatterns, List<String> excludePatterns, int maxFiles, long maxFileBytes,
        CrawlConfiguration.Output output) {
      this(includePatterns, excludePatterns, maxFiles, maxFileBytes, output, null);
    }

    public Nextcloud {
      excludedTypes = excludedTypes == null ? List.of() : List.copyOf(excludedTypes);
      includePatterns = includePatterns == null || includePatterns.isEmpty()
          ? List.of("**") : List.copyOf(includePatterns);
      excludePatterns = excludePatterns == null ? List.of() : List.copyOf(excludePatterns);
      maxFiles = maxFiles < 1 ? 10_000 : maxFiles;
      maxFileBytes = maxFileBytes < 1 ? 20_971_520 : maxFileBytes;
      output = output == null ? CrawlConfiguration.Output.defaults() : output;
    }
  }
}
