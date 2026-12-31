package tech.wenisch.contextcrate.domain;

import com.fasterxml.jackson.annotation.JsonIgnore;
import jakarta.persistence.*;
import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "app_user")
public class AppUser {
  @Id private UUID id;

  @Column(nullable = false, unique = true, length = 320)
  private String email;

  @Column(name = "password_hash", nullable = false, length = 100)
  private String passwordHash;

  @Column(nullable = false, length = 32)
  private String role;

  @Column(name = "admin_from_oidc", nullable = false)
  private boolean adminFromOidc;

  @Column(name = "password_change_required", nullable = false)
  private boolean passwordChangeRequired;

  @Column(nullable = false)
  private boolean enabled;

  @Column(name = "onboarding_crate_creation_required", nullable = false)
  private boolean onboardingCrateCreationRequired;

  @Column(name = "created_at", nullable = false)
  private Instant createdAt;

  protected AppUser() {}

  public AppUser(UUID id, String email, String hash) {
    this(id, email, hash, "ADMIN", true);
  }

  public AppUser(UUID id, String email, String hash, String role, boolean passwordChangeRequired) {
    this.id = id;
    this.email = email.trim().toLowerCase(java.util.Locale.ROOT);
    this.passwordHash = hash;
    this.role = role;
    this.passwordChangeRequired = passwordChangeRequired;
    this.enabled = true;
    this.createdAt = Instant.now();
  }

  public UUID getId() {
    return id;
  }

  public String getEmail() {
    return email;
  }

  @JsonIgnore
  public String getPasswordHash() {
    return passwordHash;
  }

  public String getRole() {
    return role;
  }

  public boolean isPasswordChangeRequired() {
    return passwordChangeRequired;
  }

  public boolean isEnabled() {
    return enabled;
  }

  public boolean isOnboardingCrateCreationRequired() { return onboardingCrateCreationRequired; }

  public Instant getCreatedAt() {
    return createdAt;
  }

  public void requireOnboardingCrateCreation() { onboardingCrateCreationRequired = true; }

  public void completeOnboardingCrateCreation() { onboardingCrateCreationRequired = false; }

  public void changePassword(String hash) {
    passwordHash = hash;
    passwordChangeRequired = false;
  }

  /** Sets an administrator-issued temporary password that must be replaced at the next sign-in. */
  public void resetPassword(String hash) {
    passwordHash = hash;
    passwordChangeRequired = true;
  }

  public void enabled(boolean value) {
    enabled = value;
  }

  /** Sets the installation role by an administrator's decision; the identity provider does not take it away. */
  public void role(String value) {
    role = value;
    adminFromOidc = false;
  }

  /** True when the administrator role came from the identity provider, which may then also end it. */
  @JsonIgnore
  public boolean isAdminFromOidc() {
    return adminFromOidc;
  }

  public void adminFromOidc() {
    role = "ADMIN";
    adminFromOidc = true;
  }
}
