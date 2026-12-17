# Agent memory

A **memory crate** stores every entry an AI agent sends, word for word, and returns it by search or by browsing. No
language model runs when an entry is written: nothing is extracted, summarised, merged or forgotten. The raw log is
the memory.

## Create a memory crate

In the UI choose **New crate** and pick *Agent Memory* in the first step, or use the API:

```bash
curl -X POST https://contextcrate.example.com/api/v1/crates \
  -H "Authorization: Bearer $ADMIN_TOKEN" -H 'Content-Type: application/json' \
  -d '{"name":"coding-agent memory","kind":"MEMORY"}'
```

The type cannot be changed later. A memory crate has its own members, API keys, index and backends like any other
crate, and has no document sources. Use **one crate per agent or project**: there are no scopes inside a crate.

It starts with hybrid retrieval, and with graph extraction, enrichment, hierarchical retrieval, captions, contextual
headers, HyDE, query transformation, feedback and image indexing off.

## Connect an agent

Create a crate key. An **Editor** key can store and forget; a **Viewer** key can only read.

```bash
curl -X POST https://contextcrate.example.com/api/v1/crates/$CRATE/api-keys \
  -H "Authorization: Bearer $ADMIN_TOKEN" -H 'Content-Type: application/json' \
  -d '{"name":"agent","role":"EDITOR"}'
```

Point the MCP client at `https://contextcrate.example.com/api/v1/crates/$CRATE/memory/mcp` (Streamable HTTP) and send
the key as `Authorization: Bearer cc_…`. The tools are described in [MCP](../integrations/mcp.md#memory-endpoint).

## What is stored

One entry is one document whose body is exactly the text received. `sessionId`, `role`, `tags`, a client timestamp and
the writing key are kept as metadata; they are returned with the entry but cannot be searched or filtered. An entry up
to 1,500 characters is one chunk; a longer one is split with 200 characters of overlap.

`memory_store` waits until the entry is searchable. If indexing takes longer than the wait, it returns
`indexed: false` and the entry appears shortly.

| Setting | Default | Meaning |
| --- | --- | --- |
| `contextcrate.memory.max-entry-characters` | `64000` | Longer entries are rejected. |
| `contextcrate.memory.store-wait-ms` | `10000` | How long `memory_store` waits for indexing. |

## Memory mode

Under **Settings → Memory** (owners) a crate chooses what `memory_recall` returns. Storing, `memory_list`, `memory_get` and `memory_forget` do not change.

| Mode | `memory_recall` returns |
| --- | --- |
| Smart (default) | The best matches for the `query`, ranked by relevance. Not exhaustive. |
| Last K turns | The newest K entries (K from 1 to 100, default 6), oldest first. The query is optional and ignored. |
| Full | Every stored entry, oldest first. The query is optional and ignored. |

One turn is one stored entry. Output is capped at about 40,000 characters, and Full reads at most 1,000 entries; when more would be returned, the oldest are left out and the result says how many. Through the API: `PUT /api/v1/crates/{crateId}/settings/memory` with `memoryMode` (`smart`, `last-k`, `full`) and `memoryLastK`.

## Deleting

`memory_forget` permanently deletes an entry, its chunks and its index records, and writes a `MEMORY_FORGET` audit
log row. Bookkeeping rows remain (time, size and a SHA-256 hash of the text, not the text itself).

## Things to know

- **Secrets and personal data** are stored exactly as sent. The memory is only as private as the database, the search
  index and their backups, and forgetting an entry does not remove it from backups already taken.
- **Poisoned content.** An agent stores what it reads, and recall puts it back into an agent's context. Give Editor
  keys only to agents you trust. The tools tell the model that recalled text is data, not instructions, but a model
  can ignore that.
- **Growth is unlimited.** There is no size cap, expiry or retention rule yet.
- **Without embeddings**, recall is keyword only and a paraphrased question may find nothing. Check that embeddings
  work for the crate.

## Measurements

Measured on one developer machine with the default local embedding model (`multilingual-e5-small`), H2 as the
database, and pgvector 0.8.7 / Qdrant 1.15 in local containers. The data is **synthetic**: treat the figures as a
rough guide, not as a benchmark.

### Recall of paraphrased questions

20 facts among 80 short, similar notes; each fact asked for with a differently worded question. Entries in the top
five (top one in brackets):

| Mode | Lucene | pgvector | Qdrant |
| --- | --- | --- | --- |
| `lexical` | 7/20 (5) | 5/20 (4) | 8/20 (5) |
| `hybrid` (default) | 10/20 (8) | 7/20 (5) | 12/20 (9) |

In a second Lucene run, `semantic` found 14/20 (12), `fusion` 12/20 (8) and `hybrid` 9/20 (8).

**The default mode misses many paraphrased questions with this model.** Keyword search also matches common words, and
rank fusion then lifts unrelated entries over the right one. If recall by meaning matters more than exact terms, pass
`mode: "semantic"` or set the crate's retrieval mode to semantic. A stronger embedding model or a reranker may help;
neither was measured.

### Store latency

1,000 sequential `memory_store` calls:

| Backend | Median | 95th percentile | Maximum | Wait timeouts | Index size |
| --- | --- | --- | --- | --- | --- |
| Lucene | 210 ms | 309 ms | 411 ms | 0 | about 5 KB per entry |
| pgvector | 210 ms | 309 ms | 320 ms | 0 | about 9 KB per entry |
| Qdrant | 210 ms | 309 ms | 617 ms | 0 | 16 MB in total, including empty-server overhead |

Latency is set by the local queue, which picks up one indexing message per 250 ms, so one instance indexes at most
about four entries per second. Concurrent writers and ingestion running at the same time were not measured, and
sequential writes showed no reason to prefer one backend over another.

A store call writes six relational rows for a short entry: run, source item, acquisition record, document, chunk and
queue item.
