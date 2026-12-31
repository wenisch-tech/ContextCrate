package tech.wenisch.contextcrate.role;

/** What a role can allow. Each one is a column of {@code access_role}; the labels are what the GUI and refusals show. */
public enum Permission {
  CREATE_CRATES(Group.CRATES, "Create crates", "Users may create their own crates."),
  ADD_MEMBERS(Group.CRATES, "Add members", "Owners may add other users to a crate whose responsible user has this role."),
  MEMORY_CRATES(Group.CRATES, "Create agent memory crates", "New crates may be agent memory crates."),
  DEFAULT_ENDPOINTS(Group.MODELS, "Use the models from the server configuration", "Crates without a model of their own fall back to the endpoints set by environment variables. Applies immediately, also to existing crates."),
  CUSTOM_ENDPOINTS(Group.MODELS, "Use own model endpoints", "Crate owners may enter their own OpenAI- or Cohere-compatible endpoint and key."),
  LOCAL_MODELS(Group.MODELS, "Change local models", "Crate owners may change the local ONNX model settings."),
  BUILT_IN_STORAGE(Group.STORES, "Use the built-in storage", "New crates may keep their files in this installation's storage."),
  BUILT_IN_SEARCH(Group.STORES, "Use the built-in search backend", "New crates may use this installation's search and vector index."),
  CUSTOM_STORAGE(Group.STORES, "Use own S3 storage", "New crates may use their own S3-compatible bucket."),
  CUSTOM_SEARCH(Group.STORES, "Use own search backend", "New crates may use their own OpenSearch, Elasticsearch, Qdrant or pgvector."),
  UNSAFE_BACKENDS(Group.STORES, "Ignore TLS certificate errors", "Own backends may have a certificate this server does not trust."),
  PERSONAL_API_KEYS(Group.FEATURES, "Personal API keys", "Switching this off also blocks existing keys."),
  CRATE_API_KEYS(Group.FEATURES, "Crate API keys", "Switching this off also blocks existing keys."),
  EXPORT_CRATES(Group.FEATURES, "Export crates", "Owners may download a crate as a bundle."),
  IMPORT_CRATES(Group.FEATURES, "Import crates", "Users may create a crate from a bundle. Creating crates must be allowed as well."),
  GRAPH(Group.FEATURES, "Knowledge graph (GraphRAG)", "Owners may switch on graph extraction."),
  EVALUATION(Group.FEATURES, "RAG evaluation", "Owners may switch on evaluation with a judge model."),
  IMAGE_DESCRIPTIONS(Group.FEATURES, "Image descriptions", "Images may be described by a vision model. Applies immediately, also to existing crates."),
  SYSTEM_PROMPTS(Group.FEATURES, "Crate system prompts", "Owners may add their own system prompt.");

  public enum Group { CRATES, MODELS, STORES, FEATURES }

  private final Group group;
  private final String label;
  private final String help;

  Permission(Group group, String label, String help) { this.group = group; this.label = label; this.help = help; }

  public Group group() { return group; }
  public String label() { return label; }
  public String help() { return help; }
  String column() { return "allow_" + name().toLowerCase(java.util.Locale.ROOT); }
}
