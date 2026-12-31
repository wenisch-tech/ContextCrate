package tech.wenisch.contextcrate.service;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tech.wenisch.contextcrate.config.ContextCrateProperties;
import tech.wenisch.contextcrate.domain.*;
import tech.wenisch.contextcrate.repository.*;
import tech.wenisch.contextcrate.role.*;

@Service
public class CrateService {
  private final CrateRepository crates;
  private final CrateMemberRepository members;
  private final AppUserRepository users;
  private final AuditLogRepository audits;
  private final CrateAccessService access;
  private final JdbcTemplate jdbc;
  private final ContextCrateProperties properties;
  private final tech.wenisch.contextcrate.repository.SharedModelRepository sharedModels;

  public CrateService(
      CrateRepository crates, CrateMemberRepository members, AppUserRepository users,
      AuditLogRepository audits, CrateAccessService access,
      JdbcTemplate jdbc, ContextCrateProperties properties,
      tech.wenisch.contextcrate.repository.SharedModelRepository sharedModels) {
    this.sharedModels = sharedModels;
    this.crates = crates; this.members = members; this.users = users;
    this.audits = audits; this.access = access; this.jdbc = jdbc; this.properties = properties;
  }

  public List<Crate> accessible() {
    return access.memberships().stream().map(CrateMember::getCrateId).distinct()
        .map(crates::findById).flatMap(Optional::stream)
        .sorted(Comparator.comparing(Crate::getName, String.CASE_INSENSITIVE_ORDER)).toList();
  }

  public Crate require(UUID crateId, CrateMember.Role role) {
    access.require(crateId, role);
    return crates.findById(crateId).orElseThrow();
  }

  public List<CrateMember> members(UUID crateId) {
    require(crateId, CrateMember.Role.VIEWER);
    return members.findByCrateId(crateId);
  }

  public List<MemberView> memberViews(UUID crateId) {
    access.require(crateId, CrateMember.Role.OWNER);
    return members.findByCrateId(crateId).stream()
        .map(member -> new MemberView(member,
            users.findById(member.getUserId()).orElseThrow().getEmail()))
        .sorted(Comparator.comparing(MemberView::email, String.CASE_INSENSITIVE_ORDER))
        .toList();
  }

  public Optional<CrateMember> membership(UUID crateId) {
    return access.membership(crateId);
  }

  private PermissionService permissions;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setPermissions(PermissionService permissions) { this.permissions = permissions; }

  /** What the current user may do. */
  public EffectivePermissions callerPermissions() {
    return permissions == null ? EffectivePermissions.UNRESTRICTED : permissions.forUser(access.currentUser());
  }

  /** What applies to a crate, set by the role of the user responsible for it. */
  public EffectivePermissions cratePermissions(UUID crateId) {
    return permissions == null ? EffectivePermissions.UNRESTRICTED : permissions.forCrate(crateId);
  }

  /** The first crate of the onboarding is allowed whatever the role says about creating crates, if the role has a store to put it in. */
  public boolean onboardingCrateRequired() {
    return access.currentUser().isOnboardingCrateCreationRequired() && hasStores(callerPermissions());
  }

  /** Refuses to add this many bytes to a new crate of the current user in the built-in storage. */
  public void requireStorage(long additional) {
    if (permissions != null) permissions.requireStorage(access.currentUser(), additional);
  }

  private static boolean hasStores(EffectivePermissions allowed) {
    return (allowed.allows(Permission.BUILT_IN_STORAGE) || allowed.allows(Permission.CUSTOM_STORAGE))
        && (allowed.allows(Permission.BUILT_IN_SEARCH) || allowed.allows(Permission.CUSTOM_SEARCH));
  }

  public boolean canCreate() { return createRefusal() == null; }

  /** Why the current user cannot create a crate, or null when they can. */
  public String createRefusal() {
    var allowed = callerPermissions();
    if (!hasStores(allowed)) return "Your role allows no storage or no search backend for new crates.";
    if (onboardingCrateRequired()) return null;
    if (!allowed.allows(Permission.CREATE_CRATES)) return "Your role does not allow you to create crates.";
    long limit = allowed.limit(Limit.CRATES);
    if (limit > 0 && permissions.crates(access.currentUser().getId()) >= limit)
      return "You have reached your limit of " + limit + (limit == 1 ? " crate." : " crates.");
    return null;
  }

  @Transactional
  public Crate update(UUID crateId, String name, String description) {
    access.requireMutable(crateId, CrateMember.Role.OWNER);
    Crate crate = crates.findById(crateId).orElseThrow();
    crate.update(name, description);
    return crates.save(crate);
  }

  // Dedicated storage / search backend (optional collaborators keep the service usable without them).
  private tech.wenisch.contextcrate.repository.CrateBackendSettingsRepository backendSettings;
  private tech.wenisch.contextcrate.storage.StorageConnectionTester storageTester;
  private tech.wenisch.contextcrate.index.SearchBackendTester searchTester;
  private tech.wenisch.contextcrate.storage.RoutingArtifactStore routingStore;
  private tech.wenisch.contextcrate.index.RoutingSearchIndex routingIndex;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setBackends(tech.wenisch.contextcrate.repository.CrateBackendSettingsRepository repository,
      tech.wenisch.contextcrate.storage.StorageConnectionTester storageTester, tech.wenisch.contextcrate.index.SearchBackendTester searchTester,
      tech.wenisch.contextcrate.storage.RoutingArtifactStore store, tech.wenisch.contextcrate.index.RoutingSearchIndex index) {
    this.backendSettings = repository; this.storageTester = storageTester; this.searchTester = searchTester;
    this.routingStore = store; this.routingIndex = index;
  }

  public Crate create(String name, String description) { return create(name, description, null); }

  /** Tests a storage configuration before the crate exists (the dialog's "Test connection"). */
  public tech.wenisch.contextcrate.backend.ConnectionTest testStorage(tech.wenisch.contextcrate.backend.BackendChoice.StorageChoice choice) {
    requireBackendPolicy(true, false);
    requireUnsafeAllowed(Boolean.TRUE.equals(choice.trustAllCertificates()), "storage");
    return storageTester.test(choice.toConfig());
  }

  public tech.wenisch.contextcrate.backend.ConnectionTest testSearchBackend(tech.wenisch.contextcrate.backend.BackendChoice.SearchChoice choice) {
    requireBackendPolicy(false, true);
    requireUnsafeAllowed(Boolean.TRUE.equals(choice.trustAllCertificates()), "searchBackend");
    return searchTester.test(choice.toConfig());
  }

  /** The creation right and the matching permission are required to even test a configuration, so the test cannot be used to probe the network. */
  private void requireBackendPolicy(boolean storage, boolean search) {
    requireCreate();
    var allowed = callerPermissions();
    if (storage && !allowed.allows(Permission.CUSTOM_STORAGE))
      throw new tech.wenisch.contextcrate.backend.BackendValidationException("storage", "Dedicated storage is not enabled for your role", null);
    if (search && !allowed.allows(Permission.CUSTOM_SEARCH))
      throw new tech.wenisch.contextcrate.backend.BackendValidationException("searchBackend", "A dedicated search backend is not enabled for your role", null);
  }

  private void requireCreate() {
    String refusal = createRefusal();
    if (refusal != null) throw LimitExceededException.notAllowed(refusal);
  }

  /** Skipping TLS validation for a crate's own backend is an administrator decision. */
  private void requireUnsafeAllowed(boolean requested, String field) {
    if (requested && !callerPermissions().allows(Permission.UNSAFE_BACKENDS))
      throw new tech.wenisch.contextcrate.backend.BackendValidationException(field,
          "Ignoring TLS certificate errors is not enabled for your role. Use a certificate your server trusts.", null);
  }

  /** A part without its own backend uses the installation's, which the role has to allow. */
  private void requireBuiltInStores(tech.wenisch.contextcrate.backend.BackendChoice choice) {
    var allowed = callerPermissions();
    if ((choice == null || !choice.customStorage()) && !allowed.allows(Permission.BUILT_IN_STORAGE))
      throw new tech.wenisch.contextcrate.backend.BackendValidationException("storage", "Your role requires a storage of your own", null);
    if ((choice == null || !choice.customSearch()) && !allowed.allows(Permission.BUILT_IN_SEARCH))
      throw new tech.wenisch.contextcrate.backend.BackendValidationException("searchBackend", "Your role requires a search backend of your own", null);
  }

  /** Checks the choice against the policy and the connection tests; returns the settings to store, or {@code null} for the global providers. */
  private CrateBackendSettings validatedBackends(tech.wenisch.contextcrate.backend.BackendChoice choice, UUID crateId) {
    if (choice == null || !(choice.customStorage() || choice.customSearch())) return null;
    if (backendSettings == null) throw new IllegalStateException("Dedicated backends are not available");
    requireBackendPolicy(choice.customStorage(), choice.customSearch());
    if (choice.customStorage()) requireUnsafeAllowed(Boolean.TRUE.equals(choice.storage().trustAllCertificates()), "storage");
    if (choice.customSearch()) requireUnsafeAllowed(Boolean.TRUE.equals(choice.searchBackend().trustAllCertificates()), "searchBackend");
    CrateBackendSettings row = new CrateBackendSettings(crateId);
    if (choice.customStorage()) {
      var config = choice.storage().toConfig();
      var test = storageTester.test(config);
      if (!test.ok()) throw new tech.wenisch.contextcrate.backend.BackendValidationException("storage", failure("The storage cannot be used", test), test);
      row.s3(config);
    }
    if (choice.customSearch()) {
      var config = choice.searchBackend().toConfig();
      var test = searchTester.test(config);
      if (!test.ok()) throw new tech.wenisch.contextcrate.backend.BackendValidationException("searchBackend", failure("The search backend cannot be used", test), test);
      row.index(config);
    }
    return row;
  }

  private static String failure(String prefix, tech.wenisch.contextcrate.backend.ConnectionTest test) {
    return test.steps().stream().filter(s -> s.status() == tech.wenisch.contextcrate.backend.ConnectionTest.Status.FAILED).findFirst()
        .map(s -> prefix + ": " + s.label() + " failed. " + (s.detail() == null ? "" : s.detail())).orElse(prefix);
  }

  @Transactional
  public Crate create(String name, String description, tech.wenisch.contextcrate.backend.BackendChoice choice) {
    return create(name, description, choice, Crate.Kind.DOCUMENT);
  }

  /** @param kind what the crate holds; {@code null} means documents. It cannot be changed later. */
  @Transactional
  public Crate create(String name, String description, tech.wenisch.contextcrate.backend.BackendChoice choice, Crate.Kind kind) {
    Crate.Kind crateKind = kind == null ? Crate.Kind.DOCUMENT : kind;
    AppUser user = access.currentUser();
    requireCreate();
    if (crateKind == Crate.Kind.MEMORY) callerPermissions().require(Permission.MEMORY_CRATES);
    requireBuiltInStores(choice);
    UUID crateId = UUID.randomUUID();
    CrateBackendSettings backend = validatedBackends(choice, crateId);
    // Checked again under a lock, right before the crate counts: two requests at once must not both take the last place.
    if (permissions != null && !onboardingCrateRequired()) permissions.requireRoomForCrate(user);
    // Flushed rather than saved: initializeConfiguration writes through JdbcTemplate, which does
    // not trigger a Hibernate flush, so the crate row must already exist for its foreign keys.
    Crate crate = crates.saveAndFlush(new Crate(crateId, name, description, user.getId(), crateKind));
    if (backend != null) {
      backendSettings.save(backend);
      if (routingStore != null) routingStore.invalidate(crateId);
      if (routingIndex != null) routingIndex.invalidate(crateId);
    }
    members.save(new CrateMember(crate.getId(), user.getId(), CrateMember.Role.OWNER, user.getId()));
    initializeConfiguration(crate.getId());
    if (crateKind == Crate.Kind.MEMORY) applyMemoryProfile(crate.getId());
    audits.save(new AuditLog(crate.getId(), user.getEmail(), "CRATE_CREATED", crate.getId().toString(), name));
    if (user.isOnboardingCrateCreationRequired()) {
      user.completeOnboardingCrateCreation();
      users.save(user);
    }
    return crate;
  }

  @Transactional
  public CrateMember addMember(UUID crateId, String email, CrateMember.Role role) {
    access.requireMutable(crateId, CrateMember.Role.OWNER);
    AppUser actor = access.currentUser();
    AppUser user = users.findByEmailIgnoreCase(email).orElseThrow();
    var existing = members.findByCrateIdAndUserId(crateId, user.getId());
    if (existing.isEmpty()) requireRoomForMember(crateId, user.getId());
    CrateMember member = existing.orElse(new CrateMember(crateId, user.getId(), role, actor.getId()));
    member.role(role); members.save(member);
    audits.save(new AuditLog(crateId, actor.getEmail(), "MEMBER_UPDATED", user.getEmail(), role.name()));
    return member;
  }

  /** The role of the user responsible for the crate decides, whichever owner adds the member. That user is not counted. */
  private void requireRoomForMember(UUID crateId, UUID userId) {
    var allowed = cratePermissions(crateId);
    UUID responsible = permissions == null ? null : permissions.responsibleUser(crateId);
    if (allowed.unrestricted() || userId.equals(responsible)) return;
    if (!allowed.allows(Permission.ADD_MEMBERS)) throw LimitExceededException.notAllowed("Members cannot be added to this crate");
    if (allowed.limit(Limit.MEMBERS) == 0) return;
    permissions.lockCrate(crateId);
    allowed.requireRoom(Limit.MEMBERS, additionalMembers(crateId, responsible));
  }

  private long additionalMembers(UUID crateId, UUID responsible) {
    return members.findByCrateId(crateId).stream().filter(m -> !m.getUserId().equals(responsible)).count();
  }

  /** Roles that give their users access to the crate. */
  public List<PermissionService.RoleAccess> roleAccess(UUID crateId) {
    return permissions == null ? List.of() : permissions.roleAccess(crateId);
  }

  /** Why no member can be added to the crate, or null when one can. */
  public String addMemberRefusal(UUID crateId) {
    var allowed = cratePermissions(crateId);
    if (!allowed.allows(Permission.ADD_MEMBERS)) return "Members cannot be added to this crate.";
    long limit = allowed.limit(Limit.MEMBERS);
    return limit > 0 && additionalMembers(crateId, permissions.responsibleUser(crateId)) >= limit
        ? "This crate has reached its limit of " + limit + (limit == 1 ? " additional member." : " additional members.") : null;
  }

  @Transactional
  public void removeMember(UUID crateId, UUID userId) {
    access.requireMutable(crateId, CrateMember.Role.OWNER);
    CrateMember member = members.findByCrateIdAndUserId(crateId, userId).orElseThrow();
    if (member.getRole() == CrateMember.Role.OWNER
        && members.countByCrateIdAndRole(crateId, CrateMember.Role.OWNER) <= 1)
      throw new IllegalStateException("A crate must retain at least one owner");
    members.delete(member);
  }

  private void initializeConfiguration(UUID crateId) {
    jdbc.update("""
        insert into crate_rag_settings(crate_id, strict_grounding, allow_client_history,
          inline_citations, structured_sources, retrieval_mode, retrieval_strategy,
          proposition_failure_policy, source_limit)
        values (?, false, true, true, true, 'hybrid', 'standard', 'fail-indexing', ?)
        """, crateId, properties.answering().sourceLimit());
    var allowed = cratePermissions(crateId);
    // A model the administrator marked as default is preselected, and switched on, for new crates.
    UUID embedding = defaultModel(tech.wenisch.contextcrate.domain.SharedModel.Kind.EMBEDDING, allowed);
    UUID reranking = defaultModel(tech.wenisch.contextcrate.domain.SharedModel.Kind.RERANKING, allowed);
    UUID answer = defaultModel(tech.wenisch.contextcrate.domain.SharedModel.Kind.ANSWER, allowed);
    jdbc.update("""
        insert into crate_provider_settings(crate_id, embeddings_enabled, embeddings_provider,
          answering_enabled, reranking_enabled, embedding_shared_model_id, reranking_shared_model_id,
          answering_shared_model_id)
        values (?, true, ?, ?, ?, ?, ?, ?)
        """, crateId, embedding == null ? "local" : "openai-compatible", answer != null,
        reranking != null ? Boolean.TRUE : null, embedding, reranking, answer);
    // A judge model marked as default for new crates is preselected (evaluation itself stays off).
    UUID judge = defaultModel(tech.wenisch.contextcrate.domain.SharedModel.Kind.JUDGE, allowed);
    if (judge != null && allowed.allows(Permission.EVALUATION)) jdbc.update("insert into crate_evaluation_settings(crate_id, judge_shared_model_id) values (?, ?)", crateId, judge);
    jdbc.update("""
        insert into crate_index_generation(crate_id, generation, status,
          configuration_fingerprint, document_count, created_at, activated_at)
        values (?, 1, 'ACTIVE', 'initial', 0, current_timestamp, current_timestamp)
        """, crateId);
  }

  /**
   * The retrieval profile of a memory crate: hybrid search over the verbatim text. Graph, enrichment, summaries, captions and
   * headers are off already; image indexing has to be switched off.
   */
  private void applyMemoryProfile(UUID crateId) {
    jdbc.update("update crate_rag_settings set retrieval_mode = 'hybrid', image_indexing_enabled = false where crate_id = ?", crateId);
    jdbc.update("insert into crate_memory_settings (crate_id, facts_enabled, relations_enabled) values (?, true, true)", crateId);
    if (ragSettings == null) return;
    try {
      ragSettings.validateProviders(crateId);
    } catch (IllegalArgumentException missing) {
      return; // Without embeddings and an answer model the crate stays on standard retrieval.
    }
    // A memory must never be lost, so an entry whose propositions fail is indexed as it is.
    jdbc.update("update crate_rag_settings set retrieval_strategy = 'proposition', proposition_failure_policy = 'embed-source-chunk' where crate_id = ?", crateId);
  }

  private tech.wenisch.contextcrate.answer.RagSettingsService ragSettings;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  void setRagSettings(tech.wenisch.contextcrate.answer.RagSettingsService ragSettings) {
    this.ragSettings = ragSettings;
  }

  private UUID defaultModel(tech.wenisch.contextcrate.domain.SharedModel.Kind kind, EffectivePermissions allowed) {
    return sharedModels.findByKindAndDefaultForNewCratesTrue(kind).stream()
        .filter(tech.wenisch.contextcrate.domain.SharedModel::isAvailableToUsers)
        .map(tech.wenisch.contextcrate.domain.SharedModel::getId).filter(allowed::allowsModel).findFirst().orElse(null);
  }

  public record MemberView(CrateMember member, String email) { }
}
