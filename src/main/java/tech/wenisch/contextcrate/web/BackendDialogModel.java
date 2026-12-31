package tech.wenisch.contextcrate.web;

import org.springframework.ui.Model;
import tech.wenisch.contextcrate.config.ContextCrateProperties;
import tech.wenisch.contextcrate.role.EffectivePermissions;
import tech.wenisch.contextcrate.role.Permission;
import tech.wenisch.contextcrate.util.InsecureSsl;

/** The model attributes of the storage and search choice (create and duplicate dialog). */
final class BackendDialogModel {
  private BackendDialogModel() {}

  /** @param allowed what the user who creates the crate may do; @param properties the configuration, or {@code null} */
  static void add(Model model, EffectivePermissions allowed, ContextCrateProperties properties) {
    model.addAttribute("allowCustomStorage", allowed.allows(Permission.CUSTOM_STORAGE));
    model.addAttribute("allowCustomSearchBackend", allowed.allows(Permission.CUSTOM_SEARCH));
    model.addAttribute("allowUnsafeBackends", allowed.allows(Permission.UNSAFE_BACKENDS));
    model.addAttribute("allowBuiltInStorage", allowed.allows(Permission.BUILT_IN_STORAGE));
    model.addAttribute("allowBuiltInSearch", allowed.allows(Permission.BUILT_IN_SEARCH));
    model.addAttribute("allowMemoryCrates", allowed.allows(Permission.MEMORY_CRATES));
    model.addAttribute("globalTrustAll", InsecureSsl.globalTrustAll());
    model.addAttribute("globalStorage", properties == null || !"s3".equals(properties.artifacts().backend()) ? "local file storage" : "S3 storage");
    model.addAttribute("globalSearch", properties == null ? "search index" : switch (properties.index().backend()) {
      case "opensearch" -> "OpenSearch cluster";
      case "elasticsearch" -> "Elasticsearch cluster";
      case "qdrant" -> "Qdrant server";
      case "pgvector" -> "PostgreSQL pgvector index";
      default -> "built-in Lucene index";
    });
  }
}
