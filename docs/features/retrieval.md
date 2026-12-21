# Retrieval

ContextCrate supports two crate-scoped chunk retrieval strategies. **Standard retrieval** is the default and indexes each source chunk directly. **Proposition retrieval** converts each chunk into independently understandable factual statements and indexes only statements that pass grading. Document-level records are unchanged.

Configure the strategy on the crate **Settings** page or with `PUT /api/v1/crates/{crateId}/settings/rag`:

```json
{
  "strictGrounding": false,
  "allowClientHistory": true,
  "allowClientTools": false,
  "inlineCitations": true,
  "structuredSources": true,
  "retrievalMode": "hybrid",
  "retrievalStrategy": "proposition",
  "propositionFailurePolicy": "fail-indexing",
  "sourceLimit": 8
}
```

Proposition retrieval requires enabled, configured embedding and answer providers. It reuses the crate's OpenAI-compatible answer endpoint, model, credentials, headers, timeout, and output-token limit. Generation and grading are deterministic non-streaming requests with temperature zero.

> **Repeated content:** [dartboard retrieval](dartboard-retrieval.md) retrieves more candidates and picks the K
> that are relevant and different from each other.
>
> **Large crates:** [hierarchical retrieval](hierarchical-retrieval.md) adds a summary level: sections are
> found first, then chunks are searched only inside them.
>
> **Neighbouring chunks:** the [context window](context-window.md) expands each matched chunk with the chunks before and after it when the answer is prepared.
>
> **Index time or query time?** Proposition retrieval and [contextual chunk
> headers](contextual-headers.md) change what is **indexed** and rebuild the index when switched.
> [HyDE](hyde.md) changes what is **searched with** at question time and needs no rebuild. They can
> be combined, except that propositions are not given a header because they already stand alone.

## Retrieval modes

| Mode | What it does |
|---|---|
| `lexical` | Keyword search only (BM25; see [search backends](../search-backends.md) for what each backend uses). |
| `semantic` | Vector search only. |
| `hybrid` | Both searches, merged by **rank** with reciprocal-rank fusion. The raw scores are ignored. |
| `fusion` | Both searches, merged by **score** after normalization, with a weight. See below. |

## Fusion retrieval

Fusion retrieval builds on the indexes that already exist: every chunk is embedded into the vector index and
tokenized into the keyword index (BM25 or the backend's equivalent). At question time:

1. The keyword search and the vector search are started **in parallel**, so the search takes as long as the slower one.
2. Each returns its top candidates (the candidate limit, 100 by default): the vector search with similarity
   scores, the keyword search with keyword scores.
3. The scores of each list are **min-max normalized** to 0-1: the best hit of a list becomes 1, the worst 0
   (`(score - min) / (max - min)`; if all scores of a list are equal they all become 1). This is needed
   because the two score types are on different scales (BM25 values can be 10 or more, cosine similarities lie between 0 and 1).
4. The final score is `w * vector + (1 - w) * keyword`, where `w` is the **vector weight** of the crate. A chunk that
   only one search found scores 0 in the other.
5. Chunks are ranked by the final score. Optional [reranking](../reranking.md), grading, the
   [context window](context-window.md) and compression then run as usual, and the top chunks go to the answer model.

Choose fusion in **Settings → Retrieval → Default retrieval mode** and set **Fusion: weight of the vector search**
(default 0.5; 0 = keyword only, 1 = vector only), or with the API:

```json
{ "retrievalMode": "fusion", "fusionVectorWeight": 0.6 }
```

The `lexicalScore` and `semanticScore` of a search hit keep the raw scores of the two searches; `score` is the
final value between 0 and 1. A search request can also pass `mode=fusion` (REST, MCP).

**When to use it instead of hybrid:** rank fusion treats a rank-1 hit like any other rank-1 hit; score fusion keeps
how much better a hit is than the next one, and lets you favour exact terms (lower weight) or meaning (higher weight).
Because min-max depends on the other hits in the list, scores are only comparable within one search. Fusion needs
embeddings; without them it fails like `hybrid` and `semantic` do. PgVector's keyword scores come from
PostgreSQL full-text ranking without IDF, so rare terms count less there than with the BM25 backends.

## Generation and grading

ContextCrate makes two independent LLM calls for each chunk. The first asks for JSON propositions. Every proposition must state one fact, work without additional context, replace pronouns and ambiguous references with full names, preserve dates, data, names, and qualifications, and contain a clear subject, verb, and object.

The second call starts with a new message context and receives the original chunk plus all generated propositions. It assigns four integer scores from 1 through 10:

1. Fidelity to the original statement.
2. Comprehensibility without further context.
3. Completeness of stated data, names, and qualifications.
4. Focus and freedom from unnecessary words.

A proposition is accepted only when **every score is 8–10**. Scores are never averaged. Malformed JSON, mismatched ordinals, missing ratings, out-of-range scores, provider errors, and a result with no accepted propositions invoke the configured failure policy.

```mermaid
flowchart TD
  CH[Source chunk] --> GEN[LLM call 1:<br/>generate propositions as JSON]
  GEN --> EV[LLM call 2, fresh context:<br/>chunk + propositions,<br/>four scores 1-10 each]
  EV --> T{Every score<br/>8-10?}
  T -- yes --> ACC[Accepted proposition]
  T -- no --> REJ[Rejected, stored with scores]
  GEN -- malformed or error --> F
  EV -- malformed or error --> F
  ACC --> IDX[Separate lexical + vector record<br/>keeps original chunk ID and text]
  REJ --> N{Any accepted?}
  N -- no --> F{Failure policy}
  F -- fail-indexing --> FI[Task fails and is retried]
  F -- skip-chunk --> SK[Chunk omitted from retrieval]
  F -- embed-source-chunk --> EM[Original chunk indexed]
```

At query time the records are folded back together:

```mermaid
flowchart LR
  S[Search] --> P[Matching propositions]
  P --> DD[Deduplicate by source chunk]
  DD --> FU[Fusion, limit, reranking<br/>strongest proposition = snippet]
  FU --> ANS[Answer and citations get<br/>the complete original chunk]
```

## Example

The illustrative chunk below comes from an operations guide:

> *It supports TLS 1.3. Restart it after changing the certificate, otherwise the old one stays in use.*

Embedded as it is, "it" has no meaning and a search for "restart Nginx after certificate change"
may miss it. The generation call returns standalone facts:

1. Nginx supports TLS 1.3.
2. Nginx must be restarted after its certificate is changed.
3. If Nginx is not restarted after a certificate change, the old certificate stays in use.

Each fact is rated by the second call. Facts 1 and 2 may score 9–10 on all four scales and be
accepted. Fact 3 could score 7 on *focus* because it repeats fact 2, and is then rejected. Only
accepted facts are embedded and indexed; the search result still opens the whole original chunk.

## Standard or proposition retrieval?

| | Standard | Proposition |
|---|---|---|
| Indexing cost | One embedding per chunk | Two LLM calls per chunk plus one embedding per accepted proposition |
| Query-time cost | Unchanged | Unchanged, apart from a larger index |
| Good for | Most documentation, code, FAQs | Dense prose with pronouns and implicit references: policies, manuals, reports, wikis |
| Weak for | Chunks that depend on context ("it", "the above") | Source code and tables, which do not break down into facts well |
| Failure mode | Poor recall for context-dependent chunks | Indexing fails or skips chunks if the model is unavailable or answers badly |

Start with standard retrieval. Switch a crate to propositions when you see good content that is
not found, and the missing chunks are the ones that rely on surrounding context.

## Rebuilds and caching

Evaluations are keyed by a fingerprint of the chunk's content hash, the model and endpoint, and the
prompt version. This has practical consequences:

- Re-running an ingestion job over unchanged content **reuses** the stored evaluations and makes no
  LLM calls.
- Changing the answer model or endpoint **invalidates** the cache. The next rebuild pays the full cost again.
- Edited chunks are re-evaluated; untouched chunks in the same document are not.
- Switching from `proposition` back to `standard` needs no LLM calls; the chunk records are indexed directly.
- If a rebuild fails part-way, the previous active index keeps serving searches.

## Troubleshooting

| Symptom | Likely cause | What to do |
|---|---|---|
| Indexing tasks keep failing and retrying | Policy is `fail-indexing` and the model returns invalid JSON, or the endpoint is down | Check the answer model settings and its logs; use a model that follows JSON instructions reliably, or choose `skip-chunk` while investigating |
| Many chunks are missing from search | Policy `skip-chunk` and strict scores reject most propositions | Review rejected propositions on the document details page; try a stronger model, or `embed-source-chunk` |
| Rebuild is slow and costly | Cache invalidated by a model change | Expected once; plan model changes before large re-ingestions |
| Search snippets show a short sentence instead of the paragraph | By design: the strongest proposition is the snippet | Use the chunk text from the result; answers and citations always get the full chunk |

## Failure policies

| Policy | Behavior |
| --- | --- |
| `fail-indexing` | Default. Fail the index task so the pipeline retries it and eventually exposes failed work. |
| `skip-chunk` | Continue indexing but omit the affected chunk from retrieval. |
| `embed-source-chunk` | Index the original chunk, allowing a deliberately mixed proposition/standard generation. |

Generation-based rebuilds keep the previous active index when a new generation fails.

## Storage and search behavior

Evaluations persist with their model, prompt version, source hash, status, diagnostics, proposition text, four scores, and acceptance state. A matching fingerprint is reused during rebuilds; source, model, endpoint, or prompt changes invalidate it. The document details page and chunk propositions API expose accepted and rejected results.

Each accepted proposition becomes a separate lexical and vector record, but retains the original chunk ID and source text. ContextCrate deduplicates records by source chunk before fusion, limiting, reranking, or answer-source selection. The strongest proposition supplies the search snippet and reranking text; answer generation and citations receive the complete original chunk.

## Cost and privacy

Proposition retrieval adds two LLM requests for every uncached chunk plus embedding work for every accepted proposition. Source chunks and generated propositions are sent to the configured answer provider. Prompts and credentials are not written to audit logs, but evaluations and scores are stored in the crate database. Use TLS and treat the provider as a data processor.

## Generated questions as index records

With [document enrichment](document-enrichment.md) the index also holds, for each chunk, the questions a model wrote for it. A hit whose best record is such a question is reported as its parent chunk: the chunk text is the content, the snippet and the reranking input, and each chunk appears once.
