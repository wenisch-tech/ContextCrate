# Embeddings and hybrid retrieval

With [proposition retrieval](features/retrieval.md), chunk vectors are created from accepted propositions instead of source-chunk text. Query and document-level embeddings are unchanged, and answer context still contains the original chunk.

ContextCrate retrieves source documents and chunks. It does not generate answers yet: a future LLM receives the retrieved chunks and the user's question. The embedding model used for retrieval and that future LLM are independent choices.

## Retrieval modes

`lexical` is the existing BM25-style keyword retrieval. `semantic` embeds the question and finds nearby vectors. `hybrid` runs both and combines their ranked lists with reciprocal-rank fusion (RRF), which avoids treating BM25 and vector scores as comparable. The deployment default is `hybrid` when embeddings are healthy; clients can override it with `GET /api/v1/crates/{crateId}/search?q=...&mode=lexical|semantic|hybrid`.

Responses include the selected mode, final score, and lexical/semantic component scores. `POST /api/v1/index/rebuild` recreates the derived v2 vector index from canonical documents and chunks, without crawling again.

An optional [reranking](reranking.md) stage can rescore retrieved candidates using a cross-encoder.
It runs after lexical, semantic, or RRF-hybrid retrieval and does not require rebuilding vectors.

## Local default

The default provider is `local`. It uses the pinned `Xenova/multilingual-e5-small` ONNX bundle in `data/models`. **The bundle is never downloaded on its own.** A crate owner opens **Settings → Embeddings**, chooses **Download model…** and confirms; the server fetches it in the background and then rebuilds that crate's index. Until then search and chat match words only. Other crates that use the same model get their vectors by choosing **Validate and rebuild index** in their own settings. It is a multilingual, CPU-friendly model and produces 384-dimensional normalized vectors. The download needs network access and disk space; later starts reuse the cache. With an OpenAI-compatible or shared model nothing is downloaded at all. In distributed deployments every process that indexes or searches needs the files, so give them a shared cache path or the same offline bundle. CPU inference is appropriate for development and modest indexing workloads, but bulk rebuilds can take time.

Set `CONTEXTCRATE_EMBEDDINGS_LOCAL_CACHE_PATH` to persistent storage. For air-gapped deployments, copy a compatible bundle into a directory containing `tokenizer.json`, `config.json`, and `onnx/model_quantized.onnx` (or `onnx/model.onnx`), then set `CONTEXTCRATE_EMBEDDINGS_LOCAL_MODEL_PATH`. This explicit path takes precedence over downloading.

Changing model, revision, dimension, or normalization requires a new vector generation and a full `POST /api/v1/index/rebuild`. Do not reuse vectors from a different model. Keep the previous index/cache until validation is complete so rollback consists of restoring the earlier configuration and rebuilding it.

## OpenAI-compatible endpoints

Set `CONTEXTCRATE_EMBEDDINGS_PROVIDER=openai-compatible` and configure:

```bash
CONTEXTCRATE_EMBEDDINGS_OPENAI_COMPATIBLE_BASE_URL=https://embedding.example/v1
CONTEXTCRATE_EMBEDDINGS_OPENAI_COMPATIBLE_MODEL=text-embedding-model
CONTEXTCRATE_EMBEDDINGS_OPENAI_COMPATIBLE_DIMENSIONS=1536
CONTEXTCRATE_EMBEDDINGS_OPENAI_COMPATIBLE_API_KEY=stored-in-a-secret
CONTEXTCRATE_EMBEDDINGS_OPENAI_COMPATIBLE_MAX_INPUT_CHARACTERS=8000
CONTEXTCRATE_EMBEDDINGS_OPENAI_COMPATIBLE_AUTOMATIC_LIMIT_RECOVERY=true
```

### Input limits and chunking

OpenAI-compatible embedding APIs have model-specific input limits. ContextCrate stores the
normalized document body and also divides it into ordered chunks. Indexing embeds the document
record plus each chunk; chunk records are what preserve coverage of the full source text for
semantic search.

For an OpenAI-compatible provider, **Maximum input characters** in the crate's **Settings →
Providers** page (or `CONTEXTCRATE_EMBEDDINGS_OPENAI_COMPATIBLE_MAX_INPUT_CHARACTERS`) is a
per-request safety limit. It defaults to 8,000 characters. During parsing, ContextCrate reduces
the configured ingestion chunk size to this limit and persists additional chunks as needed.
Therefore an oversized document is represented by multiple indexed chunks rather than losing its
tail. Existing documents keep their stored chunks; run the ingestion job again to re-chunk content
created before this setting was introduced.

The document-level embedding is a short representative vector and is capped at the same limit.
Its full text remains available for lexical retrieval. Semantic and hybrid retrieval should use
chunk results to cover the complete document.

The limit is expressed in characters because an arbitrary OpenAI-compatible endpoint does not
expose its tokenizer to ContextCrate. It is a safety cap, not an exact token conversion. For a
model with a 512-token limit, begin with 2,000 characters and reduce it if the endpoint still
reports a context-window error. Set the ingestion chunk size at or below the same value; overlap
is automatically reduced if necessary.

### Automatic limit recovery

**Automatic embedding limit recovery** is enabled by default for OpenAI-compatible endpoints.
It is configured per crate in **Settings → Providers**, or globally with
`CONTEXTCRATE_EMBEDDINGS_OPENAI_COMPATIBLE_AUTOMATIC_LIMIT_RECOVERY=true`.

When an endpoint returns an HTTP 400 that generically describes an input-token or context-window
limit, ContextCrate reduces a conservative character ceiling, saves that learned value for the
configured endpoint and model, and retries. This detection deliberately does not depend on a
specific gateway or error class. During indexing it re-chunks the affected document and rebuilds
its extraction results before retrying, so semantic coverage is not silently truncated. For an
oversized search query, semantic embedding uses a word-boundary prefix at the learned limit while
lexical matching continues to use the full query.

The configured maximum remains the administrator-controlled upper bound; the effective maximum
shown in Settings may be lower after recovery. A learned value is reset when the endpoint or model
changes. Disable the toggle to retain strict behavior: no automatic retries, learned limits, or
re-chunking. For a known endpoint limit, set **Maximum input characters** directly.

### Endpoint URL

The endpoint setting is an **API base URL**. ContextCrate removes a trailing slash and appends `/embeddings`, then sends an OpenAI-format `POST` request:

```text
{base-url}/embeddings
```

Include any version prefix required by the provider, but do not include `/embeddings` itself. For example:

| Provider | Base URL to configure | Request sent by ContextCrate |
| --- | --- | --- |
| OpenAI | `https://api.openai.com/v1` | `POST https://api.openai.com/v1/embeddings` |
| Ollama OpenAI-compatible API | `http://localhost:11434/v1` | `POST http://localhost:11434/v1/embeddings` |
| Compatible gateway | `https://embedding.example/v1` | `POST https://embedding.example/v1/embeddings` |

For example, configuring `http://localhost:11434` for Ollama omits its required `/v1` prefix and makes ContextCrate call `POST http://localhost:11434/embeddings`, which returns HTTP 404. Conversely, configuring a URL that already ends in `/embeddings` makes the request end in `/embeddings/embeddings`.

The configured model must be an embedding model supported by that endpoint; it does not need to be the same model used to generate answers. ContextCrate expects an OpenAI-style response containing one vector for every input text. The configured dimensions must match the returned vector size.

The API key, when configured, is sent as a Bearer credential and must be injected from a secret store, never job JSON or version control. The text being embedded is sent to the endpoint, so use TLS and choose an endpoint consistent with your data-boundary policy.

## Docker and Helm

The image exposes `/app/data/models` for the downloaded cache and `/models` for a mounted offline bundle. In Compose, persist `/app/data`; set provider and endpoint variables in the environment. In Helm, `embeddings.local.cachePath` defaults to `/app/data/models`; set `embeddings.local.modelPathMount` to a PVC name for an offline bundle. Use `embeddings.openaiCompatible.apiKeySecret` for a Kubernetes Secret whose `api-key` key contains the credential.

## Operations and troubleshooting

Lexical retrieval remains available if embeddings are disabled (`CONTEXTCRATE_EMBEDDINGS_ENABLED=false`) or unavailable. Semantic/hybrid requests fail clearly when no embedding provider is usable. Confirm the model directory is readable by UID 65532, that the ONNX/tokenizer files are complete, and that the configured endpoint returns vectors matching the configured dimension.

If a semantic search or an answer request fails with `Embedding endpoint returned HTTP 404`, check the base URL first. It normally means that the configured server does not expose `{base-url}/embeddings`—most commonly because a required version prefix such as `/v1` is missing, or because `/embeddings` was included in the configured base URL. Correct the URL, verify the model is available from that endpoint, then rebuild the index with `POST /api/v1/index/rebuild`. A rebuild is required because existing documents were indexed without vectors or with vectors from the previous model.

The index health detail reports backend and embedding availability, but never credentials or source text. Search indices are derived data and are rebuilt after restore or model changes; backup bundles do not copy index internals.

## See also

- [Using ContextCrate](usage.md#features) lists all features. See also [Chunking](features/chunking.md), [Retrieval](features/retrieval.md) and [Reranking](reranking.md).
