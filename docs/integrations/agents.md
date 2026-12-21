# Build an agent on a crate

This page is for a crate that holds **technical knowledge about an environment**, such as how a Kubernetes cluster is set
up: manifests, Helm values, runbooks, architecture notes. It shows how a client can use that crate to answer questions, and
how to build an agent that reads the crate and also acts through tools of its own.

ContextCrate retrieves and answers. It never runs `kubectl` or any other command. An agent that changes things brings
its own tools; the crate is what it asks before it does.

## Choose how the client uses the crate

| | **A. Ask the crate** | **B. The agent searches the crate (MCP)** | **C. Client tools through the answer model** |
| --- | --- | --- | --- |
| Who writes the answer | The crate's answer model | The agent's own model | The crate's answer model |
| Who decides what to look up | ContextCrate, once per question | The agent, as often as it likes | ContextCrate, once per question |
| Tools of the client | none | any, next to the crate's | any, passed through |
| Connect with | [OpenAI endpoint](openai.md), `POST …/answers`, or the MCP tool `ask_crate` | [MCP](mcp.md) | [OpenAI endpoint](openai.md#tool-calling), crate setting **Allow client tools** |
| Best for | "How is ingress configured?" | An agent that explores, compares and then acts | A chat UI or IDE agent that only speaks the OpenAI API |

**For an agent, prefer B.** The agent's model sees the real passages and can search again when the first result is not
enough. In C the crate retrieves once from the start of the last user message (the first 8,000 characters) and reuses that
for ten minutes, so the model cannot look something else up in the middle of a tool loop.

A and B can be combined: give the agent `ask_crate` for a quick grounded answer and `search_crate` and `fetch_document` for
the details.

## Prepare the crate

1. **Add the sources.** A Git repository is read as a snapshot over HTTPS, with credentials stored on the source for a
   private one. YAML, JSON, TOML, Terraform, Dockerfile and INI files are parsed by their type, Markdown by its headings
   (see [Parsing](../features/parsing.md)).
2. **Keep secrets out of the index.** Every passage that is retrieved is sent to the answer model, and with MCP to the
   agent's model as well. Do not index Kubernetes `Secret` manifests, files with credentials, or encrypted files whose
   names or contents you do not want in answers. Use the **Exclude globs** of the Git job; the rules follow `.gitignore`
   ([syntax](../features/parsing.md#choosing-which-git-files-are-imported)). For example:

   ```text
   Include globs:  docs/**, clusters/**, charts/**, *.md
   Exclude globs:  **/secrets/**, **/*secret*, *.enc.yaml, **/values-prod*.yaml, node_modules/
   ```

   Look at the result under **Documents** after the first run; the rules decide by file name, not by content.
3. **Helm templates are text.** A chart's `templates/` contain Go template syntax and are not valid YAML, so they are cut
   into chunks like prose and not by symbol. Rendered manifests (for instance from `helm template`, committed to the
   repository) and `values.yaml` files are the better thing to index for questions about what is deployed.
4. **Create a crate-scoped key** with the **Viewer** role. It reaches this crate and nothing else, and it cannot change
   anything:

   ```bash
   curl -X POST https://contextcrate.example.com/api/v1/crates/$CRATE/api-keys \
     -H "Authorization: Bearer $ADMIN_TOKEN" -H 'Content-Type: application/json' \
     -d '{"name":"k8s-agent","role":"VIEWER"}'
   ```

5. **Optional: a crate prompt** (Crate settings → System prompt, see [System prompts](../features/system-prompts.md)) for
   what the answer model should emphasise, for instance *"Name the cluster and namespace a statement applies to."* It affects
   paths A and C only; the agent's own model is instructed by the agent's prompt.

## Path B: connect an agent through MCP

The crate's MCP endpoint is `https://contextcrate.example.com/api/v1/crates/<crateId>/mcp` (Streamable HTTP, `Authorization: Bearer cc_…`
or `X-API-Key`). The agent then has these tools:

| Tool | Use |
| --- | --- |
| `search_crate` | Passages that match a query, in full, with title and source URI. Ranked, **not** exhaustive. |
| `fetch_document` | One document's text, in windows (`maxCharacters`, `offset`), when a passage needs its surroundings. |
| `list_documents` | Everything the crate holds, paged, with the true total. The way to answer "which files are there". |
| `list_sources` | Which repositories feed the crate. |
| `ask_crate` | A grounded, cited answer from ContextCrate's own pipeline. |
| `list_crates` | Which crates this key can reach. |

Add the endpoint to the agent's MCP servers **next to** the servers that can act, for example a Kubernetes MCP server. In
LiteLLM and Open WebUI the entry looks as in [MCP](mcp.md#litellm); an IDE agent takes the same URL and header in its
MCP configuration.

Tell the agent when to use which. A starting point for its system prompt:

```text
You operate a Kubernetes environment. Before you change anything, find out how it is meant to be set up.
- Use search_crate to look up the intended configuration, naming rules and runbooks. Search again with different
  words when the first result does not answer the question. Use fetch_document when a passage is cut off.
- search_crate returns the best matches, not all of them. For "what exists" or "is there a document about",
  use list_documents.
- The knowledge base describes the intended state and may be out of date. Check the live state with the cluster
  tools before you rely on it, and say when the two differ.
- Name the document a statement comes from. If the knowledge base has nothing on the question, say so instead of guessing.
- Ask before any change that deletes or restarts something.
```

The last two points matter most: the crate can only say what was written down, and an agent that treats old documentation as
fact acts on it.

## Path C: tools through the answer model

For a client that speaks only the OpenAI API (many chat UIs and IDE agents), turn on **Allow client tools** in the crate's
RAG settings, point the client at `https://contextcrate.example.com/api/v1/crates/<crateId>/v1`, and let it send its tools as
usual. The crate's answer model gets the client's tools and the retrieved passages, asks for a tool when it needs one, and the
client runs it. How this works, what differs from a plain question, and the settings for LiteLLM and Open WebUI are in
[Tool calling](openai.md#tool-calling).

The answer model must support function calling. If you rely on [answer verification](../features/answer-verification.md),
note that a final answer built on a tool result is not verified against the sources, and that an answer is held back until it
was verified, so a crate with verification on does not stream.

## What to expect

- **Ranked, not complete.** A search returns the most relevant passages. "List every ingress" is not a search question:
  use `list_documents` to see what exists and `fetch_document` to read it. Extraction rules (REST API only, see
  [API](../api.md)) can collect every match of a pattern at indexing time, but they are not available as an MCP tool.
- **The crate is a snapshot.** It knows the repository as of the last run. Schedule the ingestion job so it follows
  the repository, and have the agent check the live cluster for current state.
- **Answers cite their sources.** Path A numbers them `[n]`; with MCP the agent sees each passage's title and source URI
  and can name it.
- **Everything is read-only.** A Viewer key can neither change the crate nor reach another one.

## Related

- [MCP](mcp.md): endpoints, authentication, tool arguments and limits.
- [OpenAI-compatible API](openai.md): request mapping, citations, streaming and tool calling.
- [Agent memory](../features/agent-memory.md): a crate that stores what an agent itself learned, to recall in later sessions.
