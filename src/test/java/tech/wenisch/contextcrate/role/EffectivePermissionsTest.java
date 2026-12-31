package tech.wenisch.contextcrate.role;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static tech.wenisch.contextcrate.role.TestPermissions.role;

import java.util.*;
import org.junit.jupiter.api.Test;
import tech.wenisch.contextcrate.domain.ConnectorType;
import tech.wenisch.contextcrate.domain.CrateMember;

class EffectivePermissionsTest {
  private static final Set<Permission> CREATE = Set.of(Permission.CREATE_CRATES);

  @Test
  void anyRoleThatAllowsSomethingAllowsItAndTheHighestLimitApplies() {
    var merged = EffectivePermissions.merge(List.of(
        role("A", CREATE, Map.of(Limit.CRATES, 1L, Limit.SOURCES, 5L)),
        role("B", Set.of(Permission.CREATE_CRATES, Permission.GRAPH), Map.of(Limit.CRATES, 3L, Limit.SOURCES, 2L))));

    assertThat(merged.allows(Permission.GRAPH)).isTrue();
    assertThat(merged.allows(Permission.EVALUATION)).isFalse();
    assertThat(merged.limit(Limit.CRATES)).isEqualTo(3);
    assertThat(merged.limit(Limit.SOURCES)).isEqualTo(5);
    assertThat(merged.roles()).containsExactly("A", "B");
  }

  @Test
  void zeroIsUnlimitedAndBeatsEveryNumber() {
    var merged = EffectivePermissions.merge(List.of(role("A", CREATE, Map.of(Limit.CRATES, 3L)), role("B", CREATE, Map.of(Limit.CRATES, 0L))));

    assertThat(merged.limit(Limit.CRATES)).isZero();
    merged.requireRoom(Limit.CRATES, 1_000_000);
  }

  @Test
  void aRoleThatForbidsSomethingDoesNotLiftTheLimitOfAnother() {
    var merged = EffectivePermissions.merge(List.of(role("One crate", CREATE, Map.of(Limit.CRATES, 1L)), role("Readers", Set.of(), Map.of(Limit.CRATES, 0L))));

    assertThat(merged.limit(Limit.CRATES)).isEqualTo(1);
  }

  @Test
  void theShortestScheduleIntervalIsTheMostGenerous() {
    assertThat(EffectivePermissions.merge(List.of(role("A", Set.of(), Map.of(Limit.SCHEDULE_MINUTES, 60L)),
        role("B", Set.of(), Map.of(Limit.SCHEDULE_MINUTES, 1440L)))).limit(Limit.SCHEDULE_MINUTES)).isEqualTo(60);
  }

  @Test
  void aLimitIsReachedExactlyAtItsValue() {
    var one = EffectivePermissions.merge(List.of(role("A", CREATE, Map.of(Limit.CRATES, 2L))));

    one.requireRoom(Limit.CRATES, 1);
    assertThatThrownBy(() -> one.requireRoom(Limit.CRATES, 2)).isInstanceOf(LimitExceededException.class).hasMessageContaining("limit of 2")
        .satisfies(e -> assertThat(((LimitExceededException) e).status()).isEqualTo(409));
    assertThatThrownBy(() -> one.require(Permission.GRAPH)).satisfies(e -> assertThat(((LimitExceededException) e).status()).isEqualTo(403));
  }

  @Test
  void modelsConnectorsAndCratesAreCombined() {
    UUID model = UUID.randomUUID(), other = UUID.randomUUID(), crate = UUID.randomUUID();
    var a = new AccessRole(UUID.randomUUID(), "A", null, false, Set.of(), Map.of(), AccessRole.ModelAccess.SELECTED, Set.of(model),
        false, Set.of(ConnectorType.GIT), Map.of(crate, CrateMember.Role.VIEWER), List.of());
    var b = new AccessRole(UUID.randomUUID(), "B", null, false, Set.of(), Map.of(), AccessRole.ModelAccess.NONE, Set.of(),
        false, Set.of(ConnectorType.S3), Map.of(crate, CrateMember.Role.EDITOR), List.of());
    var merged = EffectivePermissions.merge(List.of(a, b));

    assertThat(merged.allowsModel(model)).isTrue();
    assertThat(merged.allowsModel(other)).isFalse();
    assertThat(merged.allowsConnector(ConnectorType.GIT)).isTrue();
    assertThat(merged.allowsConnector(ConnectorType.S3)).isTrue();
    assertThat(merged.allowsConnector(ConnectorType.HTTPS)).isFalse();
    assertThat(merged.allowsConnector(ConnectorType.MEMORY)).isTrue();
    assertThat(merged.crates()).containsEntry(crate, CrateMember.Role.EDITOR);
  }

  @Test
  void claimValuesMatchWithoutCaseAndLeadingSlash() {
    assertThat(RoleService.normalizeClaim(" /Support-Team ")).isEqualTo("support-team");
    assertThat(RoleService.normalizeClaim("a/b")).isEqualTo("a/b");
  }

  @Test
  void storageIsEnteredInGigabytes() {
    assertThat(StorageSize.bytes("0.1")).isEqualTo(100_000_000);
    assertThat(StorageSize.bytes("1,5")).isEqualTo(1_500_000_000);
    assertThat(StorageSize.bytes("")).isZero();
    assertThat(StorageSize.gigabytes(100_000_000)).isEqualTo("0.1");
    assertThatThrownBy(() -> StorageSize.bytes("-1")).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> StorageSize.bytes("much")).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void theShortestGapOfAnIrregularScheduleCounts() {
    assertThat(tech.wenisch.contextcrate.service.IngestionSchedule.shortestInterval("0 7 * * *").toMinutes()).isEqualTo(1440);
    assertThat(tech.wenisch.contextcrate.service.IngestionSchedule.shortestInterval("0,5 7 * * *").toMinutes()).isEqualTo(5);
    assertThat(tech.wenisch.contextcrate.service.IngestionSchedule.shortestInterval("*/15 * * * *").toMinutes()).isEqualTo(15);
  }
}
