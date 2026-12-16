package tech.wenisch.contextcrate.domain;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import com.fasterxml.jackson.annotation.JsonAlias;

public record SourceConfiguration(
    @Valid Website website,
    @Valid GitRepository git,
    @Valid ObjectStorage objectStorage,
    @Valid Nextcloud nextcloud) {

  public static SourceConfiguration https(String url) {
    return new SourceConfiguration(new Website(url), null, null, null);
  }

  public static SourceConfiguration git(String repositoryUrl) {
    return new SourceConfiguration(null, new GitRepository(repositoryUrl), null, null);
  }

  public static SourceConfiguration s3(ObjectStorage objectStorage) {
    return new SourceConfiguration(null, null, objectStorage, null);
  }

  public static SourceConfiguration nextcloud(Nextcloud nextcloud) {
    return new SourceConfiguration(null, null, null, nextcloud);
  }

  public SourceConfiguration withoutSecrets() {
    return new SourceConfiguration(
        website == null ? null : new Website(website.url()),
        git == null ? null : new GitRepository(git.repositoryUrl()),
        objectStorage,
        nextcloud == null ? null : nextcloud.withPassword(null));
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

  /**
   * A folder of a Nextcloud. Unlike the other connectors the login belongs to the source, because choosing
   * the folder needs it. An empty folder means all files of the account.
   */
  public record Nextcloud(
      @NotBlank String url, @NotBlank String username, String password, String folder,
      boolean trustAllCertificates) {
    public Nextcloud {
      url = url == null ? "" : url.strip()
          // A pasted browser address is cut back to where Nextcloud is installed.
          .replaceAll("[?#].*$", "")
          .replaceAll("/(index\\.php|apps|remote\\.php|login)(/.*)?$", "")
          .replaceAll("/+$", "");
      username = username == null ? "" : username.strip();
      password = password == null || password.isBlank() ? null : password.strip();
      folder = folder == null ? "" : folder.strip().replaceAll("^/+|/+$", "");
    }

    public Nextcloud withPassword(String value) {
      return new Nextcloud(url, username, value, folder, trustAllCertificates);
    }

    /** Whether a password stored for one of the two may be used for the other. */
    public boolean sameLogin(Nextcloud other) {
      return other != null && url.equals(other.url) && username.equals(other.username);
    }

    /** What people recognise the source by. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    public String location() {
      return url + " /" + folder;
    }

    @Override
    public String toString() {
      return "Nextcloud[url=" + url + ", username=" + username + ", folder=" + folder + "]";
    }
  }
}
