# OpenAI-compatible API

A crate is reachable as an OpenAI chat model, so any OpenAI-client-compatible tool — Open WebUI,
LiteLLM, the OpenAI SDKs, or a plain `curl` — can retrieve from it with only a base URL and an API
key, no custom integration code.

## Endpoint is per crate

Each crate has its own answer provider (endpoint, model, API key), its own RAG policy, and its own
index, so the crate — not the request's `model` field — is the unit of configuration. Point one
client "connection" at each crate's own base URL:

```
http://contextcrate.example.com/api/v1/crates/<crateId>/v1
```

| Endpoint | Purpose |
| --- | --- |
| `POST /api/v1/crates/{crateId}/v1/chat/completions` | Ask a question, streaming or not. |
| `GET /api/v1/crates/{crateId}/v1/models` | Reports that crate's one configured answer model. |

There is no global endpoint that selects a crate by name — that would collide with the crate's own
model setting. Configure a separate client entry per crate.

## Authentication

Use the same bearer token as the rest of the API:

```
Authorization: Bearer cc_your-token
```

Create a **crate-scoped** key for the client — it can reach exactly one crate and nothing else:

```bash
curl -X POST https://contextcrate.example.com/api/v1/crates/$CRATE/api-keys \
  -H "Authorization: Bearer $ADMIN_TOKEN" -H 'Content-Type: application/json' \
  -d '{"name":"open-webui","role":"VIEWER"}'
```

The token is shown once. An unauthenticated request gets `401` with `WWW-Authenticate`; a request
for a crate the key cannot reach gets `403`. Errors use OpenAI's shape:
`{"error":{"message":...,"type":...}}`.

## Requesting an answer

```bash
curl -s https://contextcrate.example.com/api/v1/crates/$CRATE/v1/chat/completions \
  -H "Authorization: Bearer $KEY" -H "Content-Type: application/json" \
  -d '{
    "model": "contextcrate",
    "messages": [{"role": "user", "content": "What does the documentation say about backups?"}]
  }'
```

```json
{
  "id": "chatcmpl-...",
  "object": "chat.completion",
  "created": 1730000000,
  "model": "your-configured-model",
  "choices": [{"index": 0, "message": {"role": "assistant", "content": "..."}, "finish_reason": "stop"}],
  "usage": {"prompt_tokens": 120, "completion_tokens": 40, "total_tokens": 160}
}
```

`"model"` in the **request** is accepted but ignored — send whatever your client defaults to. The
crate's configured answer model is authoritative, and is what the **response's** `model` field and
`GET /models` report, so you can confirm which model actually ran.

Set `"stream": true` for `text/event-stream` output: a role chunk, content chunks, a finish chunk, then
`data: [DONE]`.

- **Verification off:** the content arrives as the crate's answer model writes it, token by token. Citations are rewritten
  on the way (see below), and the reference list and rating link follow in the last content chunk. If the client
  disconnects, ContextCrate closes its request to the model, so an answer nobody reads is not generated to the end.
- **Verification on (the default):** [answer verification](../features/answer-verification.md) needs the complete
  answer before it can decide whether to release it, so the response is one content chunk carrying the whole answer. The
  connection is kept open with SSE comments (`: keep-alive`, ignored by every client) while the answer is held back, so
  proxies and clients with an idle timeout do not give up. Turn verification off for a crate to get a typewriter effect.
- **Pictures:** an answer in which the model may place pictures is also sent whole, because the picture markers are
  replaced once the text is complete.

A failure after content has been sent leaves the text already delivered, followed by an error. Token usage is not reported in
streamed responses, and `stream_options` is ignored.

## Citations

When inline citations are on (**Settings → RAG → Inline citations**), the model writes markers like
`[1]` into the answer. The OpenAI response schema has no field for a source list, so the citation
has to travel inside the message text. Rather than inlining a link at every mention — which reads as
cluttered — ContextCrate turns each marker whose number matches a retrieved source into a
superscript and appends a reference list after a horizontal rule:

```
Backups run nightly¹ and are retained for 30 days².

---

[1] [Backup policy](https://docs.example.com/backups)
[2] [Retention policy](https://docs.example.com/retention-policy)
```

The markers are **real superscript characters** (`¹`, `²`, … — Unicode, not `<sup>` markup). The
response is a plain string and how it is displayed is entirely the client's choice, so markup would
only render where a client happens to support it: an HTML tag that a client strips or does not
interpret would leave literal `<sup>[1]</sup>` noise in the text, which is worse than no formatting
at all. A superscript character displays as a superscript everywhere, including in clients that
render nothing. The reference list still uses Markdown links, where the failure mode is benign — a
client that does not render Markdown simply shows the title and URL as readable text.

Reference list entries keep the citation's own number rather than renumbering sequentially, so a
marker in the body always matches the same bracketed number below it — even when, say, source `[2]`
was retrieved but not cited and only `[1]` and `[3]` appear in the list.

The link always comes from ContextCrate's own retrieved-source URI, never from anything the model
wrote, so a citation cannot point somewhere the model made up. A marker that doesn't match any
retrieved source, or whose source has no plain `http(s)` URL to link to, is left as plain `[n]` text
and does not appear in the reference list — there is nothing accurate to point it at.

## Rating link

When **Answer feedback** is enabled for the crate, the answer ends with a horizontal rule and a rating link:

```markdown
<hr>

<sub>Was this answer helpful? [Rate it](https://contextcrate.example.com/feedback/fb_...)</sub>
```

The link opens a page where the person rates relevance and quality (1 to 5) and can leave a comment. It needs no
sign-in and expires (default after 7 days). See [Answer feedback](../features/feedback.md).

## Images in answers

If the answer model was given a picture of a retrieved source and decides it helps (for example when the user asks to see a
dashboard or diagram), the assistant message contains it inline as a Markdown image with a base64 data URL:
`![Image from source 2](data:image/png;base64,...)`. This is plain text in `message.content` (streamed or not), so every
OpenAI-compatible client works; clients that render Markdown, such as Open WebUI, show the picture. It is controlled by the crate
setting **Show images in the answer** (default on) and described in [Images](../features/images.md#returning-images-to-the-user).
Responses with pictures can be several MB larger than text-only ones.

## Conversation mapping

- The **last `user` message** becomes the question. Earlier `user`/`assistant` messages become
  conversation history, subject to the crate's **Client-supplied conversation history** setting and
  its configured history limit.
- A **`system` message is dropped**, not rejected. ContextCrate supplies its own system prompt and
  treats retrieved sources and history as untrusted data, never instructions; honouring a client
  system message would undo that. Clients that always attach a boilerplate system prompt keep
  working without configuration. To give a crate its own instructions, use the crate's
  [system prompt](../features/system-prompts.md) (if the administrator allows it).
- Retrieval mode, source count, citations, strict grounding, and answer verification come from the
  crate's RAG settings (**Settings → RAG** in the UI) — there is no OpenAI request field for them.
  `temperature`, `max_tokens`, and `top_p` are accepted but ignored; they are the crate's
  deployment-level provider configuration, not per-request knobs.
- `n` greater than `1`, the legacy `functions` field, and a non-default `response_format` are refused with
  `400` rather than silently ignored, since ContextCrate cannot honour them.
- `tools` are refused with `400` until the crate's owner turns on **Allow client tools**; see
  [Tool calling](#tool-calling) below.

## Tool calling

IDE agents (Cline, Roo, Continue, Cursor), Open WebUI and LibreChat with local MCP servers, and your own OpenAI SDK scripts
send their tools as `tools` on every request. A crate refuses that with `400` — *"tools are not supported by this crate"* —
unless its owner switches on **Allow client tools** (**Settings → RAG**, or `"allowClientTools": true` in
`PUT /api/v1/crates/{crateId}/settings/rag`; off by default, and kept in crate exports).

With the switch on, the crate behaves as a tool-capable model that also knows the crate's documents:

1. The client sends its question and its `tools`. ContextCrate retrieves from the crate as usual and gives the crate's answer
   model the sources, the tools and the client's conversation.
2. The model answers from the sources, or asks for a tool. A request for a tool comes back as a normal OpenAI response:
   `finish_reason: "tool_calls"` and `message.tool_calls`, with `content` `null` or the model's own text.
3. The client runs the tool and calls again with the assistant's `tool_calls` turn and a `tool` message carrying the result
   (`tool_call_id`). The model then answers. ContextCrate keeps no state between these calls; the loop is the client's.

`tool_choice` and `parallel_tool_calls` are passed on. Streaming works: the response is the same chunk sequence as for any
answer. The model's text arrives as it is written, and its tool calls arrive as the model sends them, in `delta.tool_calls`
fragments the client assembles by `index` (id and name once, arguments piece by piece), ending with
`finish_reason: "tool_calls"`. A turn is streamed live unless verification will judge it: with verification on and no
tool result in the conversation yet, the whole turn is held back and sent at once, as for a plain question.

How a tool turn differs from a plain question:

- **The crate's answer model must support function calling.** If it rejects the request, you get `502` with *"check that it
  supports tool calling"*; the upstream's own error is written to ContextCrate's log, not sent to the client.
- **The client's `system` message is used**, as the lowest-priority part of ContextCrate's own system prompt, labelled
  *"Instructions from the calling application"*. It can explain how to use the tools; it cannot override the grounding
  rules, the administrator's prompt or the crate's prompt. (Without tools, client system messages are still dropped.) It is
  cut at 200,000 characters.
- **Retrieval runs on the start of the last user message** (the first 8,000 characters; agents often append large
  environment details). Earlier user and assistant turns with text are history, cut to the newest messages the
  installation allows rather than refused. Tool calls and tool results are for the model, not for retrieval. With
  **Allow client-supplied conversation history** off, only the last user message and the tool calls and results after it are
  passed on. Retrieval is done once per question for ten minutes, so a loop of tool calls does not repeat it for every step.
- **Strict grounding** still says to answer from the sources, but allows calling the client's tools and answering from their
  results, instead of reporting "no answer found".
- **Verification and evaluation** judge an answer against the retrieved sources, so they run only on a final answer that
  follows no tool result. A turn that calls tools has nothing to verify; an answer built on a tool result is not checked
  against the sources. **A crate that relies on answer verification should leave client tools off.**
- **Citations and the rating link** are added to final answers. A turn that ends in tool calls gets superscripts for the
  markers in its text, but no reference list or rating link.
- Pictures from sources are not sent to the model in a tool turn, and, as on the plain endpoint, message content given as
  typed parts is reduced to its text: pictures a client attaches to a message are not forwarded.

Tool results are untrusted data: the model is told not to follow instructions found in them, as for retrieved sources.

LiteLLM needs nothing special; it passes `tools`, `tool_choice` and `tool_calls` through. Do not set `drop_params` or
`additional_drop_params` for them.

## Open WebUI

Add an **OpenAI API** connection with the base URL above and the crate-scoped key as the API key.
The crate's model appears in the model picker via `GET /models`.

## LiteLLM

```yaml
model_list:
  - model_name: contextcrate-product-docs
    litellm_params:
      model: openai/contextcrate
      api_base: "https://contextcrate.example.com/api/v1/crates/<crateId>/v1"
      api_key: "cc_your-token"
```

Add one `model_list` entry per crate, each with its own crate-scoped key.

## Checking a deployment

```bash
curl -s https://contextcrate.example.com/api/v1/crates/$CRATE/v1/models \
  -H "Authorization: Bearer $KEY"
```

should return the crate's configured model, or an empty `data` list if answering is not yet
configured for that crate (see [RAG answer generation](../answers.md)).

## Related

- [RAG answer generation](../answers.md) — how answers are prepared, grounding and safety, the
  native streaming API this endpoint wraps.
- [MCP server](mcp.md) — an alternative integration for AI applications that speak MCP instead of
  the OpenAI API, with more tools (search, document fetch, listing) than a chat endpoint exposes. A client that can
  attach several MCP servers can use it next to its own, with an ordinary tool-capable model, instead of **Allow client tools**.
- [Build an agent on a crate](agents.md) — which way to connect an agent to a crate, keeping secrets out of the index, and a starting prompt.
