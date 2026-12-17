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
| Token window | The newest entries whose summed token cost fits a budget (100 to 1,000,000 tokens, default 4,000), oldest first. The query is optional and ignored. |
| Full | Every stored entry, oldest first. The query is optional and ignored. |

**Token window.** Each entry costs its tokens plus 4 for the role and framing. Recall walks the entries from the newest backwards and keeps adding them while the total stays within the budget; the oldest entries that no longer fit are left out of the recall, never deleted (`memory_list` still shows them, and a larger budget brings them back). A summary, if enabled, is paid for first. The newest entry is returned even if it alone is over the budget. The **tokenizer** is configurable: `o200k_base` (GPT-4o and newer, default) or `cl100k_base` (GPT-4, GPT-3.5). Counts are exact for OpenAI models and a close estimate for others. Costs are stored per entry and recounted automatically when the tokenizer changes. Through the API: `memoryMode` `token-budget`, `tokenBudget`, `tokenizer`.

One turn is one stored entry. Output is capped at about 40,000 characters, and Full reads at most 1,000 entries; when more would be returned, the oldest are left out and the result says how many. Through the API: `PUT /api/v1/crates/{crateId}/settings/memory` with `memoryMode` (`smart`, `last-k`, `token-budget`, `full`) and `memoryLastK`.

## Sessions

Switch on **Settings → Memory → Sessions** so that each conversation has its own identity. The tools tell the agent to pass `sessionId` in every call. If `memory_store` gets none, the server creates one (`sess-` and 12 characters), returns it as `sessionId` with `sessionCreated: true` and the instruction to send it with every further call of the conversation. `memory_recall` and `memory_list` accept `sessionId`; in Full and Last K mode recall then returns only that session (without it, the whole crate, with a reminder). Smart mode stores and shows the session but does not filter by it. With sessions off, a `sessionId` the agent sends is still stored.

The **Memory** page of a memory crate lists the sessions (entries, first and last activity, summary state); a session shows its summary, the messages still waiting to be summarised and all entries. Entries stored before sessions existed appear as *(no session)*.

## Summary memory

Only for the modes **Full**, **Last K** and **Token window** (Smart searches anyway). Switch it on under **Settings → Memory**:

1. The agent stores both sides of the conversation with `memory_store` (`role` `user` and `assistant`). Each stored entry is one message in the waiting buffer of its session (of the whole crate when sessions are off).
2. When the buffer holds the configured number of messages (2 to 200, default 10), the server sends the current summary and the buffer to the summary model and asks for an update. This runs in the background and never delays or fails `memory_store`.
3. The reply replaces the summary and the folded messages leave the buffer. If the model is down or does not return the required structure, the old summary and buffer stay and the next stored entry tries again; the Memory page shows the error.
4. `memory_recall` returns the summary, then the messages since, oldest first. In Last K mode only the newest K buffered messages are shown, so keep the trigger at or below K.

The summary is not prose. It always has the three sections `## Facts`, `## Decisions` and `## Open questions` as bullet lists, is limited to 4,000 characters and is written in the language of the conversation. The raw entries are never changed or deleted; `memory_list` and `memory_get` still return them. Summaries are per session.

The summary model is chosen like the answer model: a shared answer model, or an own OpenAI-compatible endpoint with model, API key and timeout. Without either, the crate's answer model is used. The messages are sent to that model, so the crate's privacy notes apply to it as well. API: `PUT /api/v1/crates/{crateId}/settings/memory` with `sessionsEnabled` and `summary` (`enabled`, `triggerMessages`, `sharedModelId`, `baseUrl`, `model`, `apiKey`, `timeoutSeconds`); `GET` returns the same without the key. Summary settings are copied when a crate is duplicated but are not part of a backup bundle.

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
