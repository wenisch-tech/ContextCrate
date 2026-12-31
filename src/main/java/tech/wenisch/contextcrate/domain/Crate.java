package tech.wenisch.contextcrate.domain;

import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "crate")
public class Crate {
  public enum Status { ACTIVE, ARCHIVING, ARCHIVED, PURGING, PURGE_FAILED }
  /** What the crate holds: crawled documents, or the verbatim memory entries of an agent. Set once. */
  public enum Kind { DOCUMENT, MEMORY }

  @Id private UUID id;
  @Column(nullable = false, length = 200) private String name;
  @Column(length = 2000) private String description;
  @Enumerated(EnumType.STRING) @Column(nullable = false, length = 32) private Status status;
  @Enumerated(EnumType.STRING) @Column(nullable = false, length = 16, updatable = false) private Kind kind = Kind.DOCUMENT;
  @Column(name = "created_by") private UUID createdBy;
  /** The user whose role sets the limits of the crate; nobody means no limits. */
  @Column(name = "responsible_user_id") private UUID responsibleUserId;
  @Column(name = "active_index_generation", nullable = false) private int activeIndexGeneration;
  @Column(name = "created_at", nullable = false) private Instant createdAt;
  @Column(name = "updated_at", nullable = false) private Instant updatedAt;

  protected Crate() {}

  public Crate(UUID id, String name, String description, UUID createdBy) {
    this.id = id;
    this.name = requireName(name);
    this.description = blankToNull(description);
    this.createdBy = createdBy;
    this.responsibleUserId = createdBy;
    this.status = Status.ACTIVE;
    this.activeIndexGeneration = 1;
    this.createdAt = Instant.now();
    this.updatedAt = createdAt;
  }

  public Crate(UUID id, String name, String description, UUID createdBy, Kind kind) {
    this(id, name, description, createdBy);
    this.kind = java.util.Objects.requireNonNull(kind, "kind");
  }

  public void update(String name, String description) {
    requireActive();
    this.name = requireName(name);
    this.description = blankToNull(description);
    this.updatedAt = Instant.now();
  }

  public void archiveRequested() { requireActive(); status = Status.ARCHIVING; updatedAt = Instant.now(); }
  public void archived() { status = Status.ARCHIVED; updatedAt = Instant.now(); }
  public void restore() {
    if (status != Status.ARCHIVED) throw new IllegalStateException("Only archived crates can be restored");
    status = Status.ACTIVE; updatedAt = Instant.now();
  }
  public void purging() {
    if (status != Status.ARCHIVED && status != Status.PURGE_FAILED)
      throw new IllegalStateException("Archive the crate before purging");
    status = Status.PURGING; updatedAt = Instant.now();
  }
  /** Permanent deletion starts from any state except a purge that is already running. */
  public void deleting() {
    if (status == Status.PURGING) throw new IllegalStateException("This crate is already being deleted");
    status = Status.PURGING; updatedAt = Instant.now();
  }
  public void purgeFailed() { status = Status.PURGE_FAILED; updatedAt = Instant.now(); }
  public void activateGeneration(int generation) {
    if (generation < 1) throw new IllegalArgumentException("generation must be positive");
    activeIndexGeneration = generation; updatedAt = Instant.now();
  }
  public void requireActive() {
    if (status != Status.ACTIVE) throw new IllegalStateException("Crate is not active");
  }

  public void requireMemory() {
    if (kind != Kind.MEMORY) throw new IllegalStateException("Crate is not an agent memory crate");
  }

  public UUID getId() { return id; }
  public Kind getKind() { return kind; }
  public String getName() { return name; }
  public String getDescription() { return description; }
  public Status getStatus() { return status; }
  public UUID getCreatedBy() { return createdBy; }
  public UUID getResponsibleUserId() { return responsibleUserId; }
  public void responsibleUser(UUID userId) { responsibleUserId = java.util.Objects.requireNonNull(userId, "userId"); updatedAt = Instant.now(); }
  public int getActiveIndexGeneration() { return activeIndexGeneration; }
  public Instant getCreatedAt() { return createdAt; }
  public Instant getUpdatedAt() { return updatedAt; }

  private static String requireName(String value) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException("crate name is required");
    String trimmed = value.trim();
    if (trimmed.length() > 200) throw new IllegalArgumentException("crate name is too long");
    return trimmed;
  }
  private static String blankToNull(String value) { return value == null || value.isBlank() ? null : value.trim(); }
}
