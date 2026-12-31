package tech.wenisch.contextcrate.domain;

import jakarta.persistence.*;

@Entity
@Table(name = "system_setting")
public class SystemSetting {
  public enum OnboardingPolicy { ADD_TO_EXISTING_CRATE, SHOW_NEW_CRATE_DIALOG, DO_NOTHING }
  @Id private Integer id;
  @Enumerated(EnumType.STRING)
  @Column(name = "onboarding_policy", nullable = false, length = 32)
  private OnboardingPolicy onboardingPolicy;
  @Column(name = "onboarding_crate_id")
  private java.util.UUID onboardingCrateId;
  @Column(name = "time_zone", nullable = false, length = 64)
  private String timeZone;
  @Column(name = "global_system_prompt", columnDefinition = "text")
  private String globalSystemPrompt;
  public String getGlobalSystemPrompt() { return globalSystemPrompt; }
  public void globalSystemPrompt(String value) { this.globalSystemPrompt = value; }
  protected SystemSetting() {}
  public OnboardingPolicy getOnboardingPolicy() { return onboardingPolicy; }
  public java.util.UUID getOnboardingCrateId() { return onboardingCrateId; }
  public void onboardingPolicy(OnboardingPolicy policy, java.util.UUID crateId) {
    this.onboardingPolicy = policy; this.onboardingCrateId = crateId;
  }
  public String getTimeZone() { return timeZone; }
  public void timeZone(String value) { this.timeZone = value; }
}
