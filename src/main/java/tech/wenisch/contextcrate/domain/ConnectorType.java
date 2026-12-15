package tech.wenisch.contextcrate.domain;

public enum ConnectorType {
  HTTPS,
  GIT,
  /** Internal: synthetic documents made from rated answers; never created or shown by users. */
  FEEDBACK,
  /** Internal: provenance of the entries of a memory crate. */
  MEMORY;

  /** Internal connectors are never created by users and never shown to them. */
  public boolean internal() {
    return this == FEEDBACK || this == MEMORY;
  }
}
