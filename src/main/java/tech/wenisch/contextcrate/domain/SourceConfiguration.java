package tech.wenisch.contextcrate.domain;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import com.fasterxml.jackson.annotation.JsonAlias;

public record SourceConfiguration(
    @Valid Website website,
    @Valid GitRepository git,
    @Valid ObjectStorage objectStorage) {

  public static SourceConfiguration https(String url) {
    return new SourceConfiguration(new Website(url), null, null);
  }

  public static SourceConfiguration git(String repositoryUrl) {
    return new SourceConfiguration(null, new GitRepository(repositoryUrl), null);
  }

  public static SourceConfiguration s3(ObjectStorage objectStorage) {
    return new SourceConfiguration(null, null, objectStorage);
  }

  public SourceConfiguration withoutSecrets() {
    return new SourceConfiguration(
        website == null ? null : new Website(website.url()),
        git == null ? null : new GitRepository(git.repositoryUrl()),
        objectStorage);
  }

  public record Website(
      @NotBlank @JsonAlias("origin") String url) {}

  public record GitRepository(
      @NotBlank String repositoryUrl) {}

  /** Where the objects are; the keys to read them belong to the ingestion job. An empty endpoint means AWS. */
  public record ObjectStorage(
      String endpoint, String region, @NotBlank String bucket, String prefix, boolean pathStyle) {
    public ObjectStorage {
      endpoint = endpoint == null ? "" : endpoint.strip();
      region = region == null || region.isBlank() ? "us-east-1" : region.strip();
      bucket = bucket == null ? "" : bucket.strip();
      // A prefix names a folder: "docs" must not also match "docs-old/".
      prefix = prefix == null ? "" : prefix.strip().replaceAll("^/+|/+$", "");
      prefix = prefix.isEmpty() ? "" : prefix + "/";
    }

    /** What people recognise the source by. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public String location() {
      return "s3://" + bucket + "/" + prefix;
    }
  }
}
