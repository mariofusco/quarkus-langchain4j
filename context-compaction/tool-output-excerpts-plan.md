# Plan: tool output excerpts chosen by a decision model

Date: 2026-11-30
Source: https://quarkus.io/blog/context-compaction/ and the `context-compaction` module at 135a92edc.
Scope: a new `excerpts` mode of the `tool-output-pruning` strategy, where a decision model picks the parts of a pruned tool output that stay in its stub, and its evaluation in `samples/context-compaction`. Nothing is committed until asked.

## 1. Decisions (grilling of 2026-11-30)

| # | Decision |
|---|---|
| E1 | Claim to prove: higher recall than plain `tool-output-pruning` on facts that exist only in a tool output, at about the same token savings, with compaction under 1 s and nothing generated. |
| E2 | The decision model is asked about loss, not relevance: does this part of the output hold a specific fact that the assistant's reply does not state and a later turn could need. Relevance to the latest message is what `relevance` does (56% recall in the article). |
| E3 | Excerpts, not whole outputs. The decision model scores chunks of each old output and the stub carries the best ones in place of the blind prefix. Whole-output keep or prune has no room in the benchmark (section 2). |
| E4 | Built into `context-compaction` from the start (chosen over a sample-only prototype), as a mode of the existing strategy: `tool-output-pruning.preview=prefix\|excerpts`, per profile, default `prefix`. `keep-last-turns`, `min-chars`, `retrieval` and the archive are shared. `preview-chars` is the excerpt budget and keeps its default of 120. |
| E5 | The decision model sees local context only: the first user message of the conversation (the goal), then the user message, the tool call and the assistant's reply of the output's own turn. Each output is judged once, at the first compaction after it leaves `keep-last-turns`; its excerpt is cached in the conversation state and never judged again while that state lives. |
| E6 | Chunking is format-agnostic text: split at line breaks, pack lines up to the chunk size, split longer lines at the last comma, semicolon or space. A chunk is at most half the budget. No JSON parsing, no chunker interface. |
| E7 | Selection: chunks with a "yes" probability of at least 0.5 (a constant), highest first, while they fit the budget, emitted in their original order. If none qualifies the stub has no preview. An output stays whole when its stub would not be shorter. |
| E8 | Model wiring: a build-time `tool-output-pruning.decision-model-name` property requests the named decision model; when unset the default `DecisionModel` bean is used. A profile that sets `preview=excerpts` while no decision model resolves fails the application start. |
| E9 | Run-time failure of a decision call: the affected output gets the prefix preview, a note in the report and a warning in the log; nothing is cached for it, so the next compaction retries. The report is not marked `degraded`, so an outage costs one failed attempt per compaction and not one per chat request. A refused question means the chunk is not selected. |
| E10 | All decision requests of a compaction are sent with `decideAsync` and then awaited. |
| E11 | Evaluation rows added to the sample: `tool-output-prefix-300` (control, config only), `tool-output-excerpts`, `tool-output-digest` (the competitor: a digest written by the summarizer model, as a custom strategy in the sample's `src/test`) and `pipeline-excerpts`. All use a 300-character budget. |
| E12 | The published question sets and protocol stay as they are (chosen over adding tool-only questions and a model-free metric): no harness change, three repeats. The new rows go into `StrategyEvaluationTest`, whose summary gains a tool-only recall column computed from the graded answers. |
| E13 | Decision model of the evaluation: the OpenAI default decision model on the sample's API key. |
| E14 | The sample stays pinned to 2.0.0. The evaluation runs locally with `-Dquarkus-langchain4j.version=999-SNAPSHOT`. |
| E15 | Gate: the module change is proposed upstream only if `tool-output-excerpts` beats `tool-output-prefix-300` by at least one of the three tool-only questions, with token savings within 3 points of the control and the worst compaction under 1 s. Otherwise the numbers are reported and the work stops. Promoting the digest, if it wins, is a separate decision. |
| E16 | New runtime code and tests use no lambdas, method references or streams (`AGENTS.md`), although the neighbouring code does. Module tests use a stub `DecisionModel`, like the neighbours' `FakeModel`. |

## 2. Verified starting point

- The stub is built in `ToolOutputPruningStrategy.prune` (`strategies/ToolOutputPruningStrategy.java:101-113`): tool name, size, the first `previewChars` characters, and a retrieval hint when `retrieval=tool`. The loop over turns is at `:66-99`. The strategy keeps no state today.
- Strategies of a profile are created by `StrategyFactory.create` (`strategies/StrategyFactory.java:49-69`), called at startup by `DefaultCompactionProfiles` (`runtime/DefaultCompactionProfiles.java:181-198`), which is `@Startup` and wraps any `CompactionException` with the profile name. A failure there fails the application start.
- Model names are build-time fixed in `CompactionModelsConfig`, because model beans only exist for names requested during the build; `CompactionProcessor.requestSummaryModel` (`deployment/.../CompactionProcessor.java:92-95`) requests the summarizer's chat model. The `summary` and `relevance` groups already exist in both the run-time and the build-time mapping.
- `RequestDecisionModelBeanBuildItem` exists in core. Requesting a decision model when no provider offers one fails the build (`BeansProcessor.selectProvider`, `core/deployment/.../BeansProcessor.java:632-648`), unless the application declares its own `DecisionModel` bean. The default decision model bean is also created when `quarkus.langchain4j.decision-model.provider` is set (`:499-509`).
- Decision API (`langchain4j-core` 1.24.0): one `DecisionRequest` is one input plus named questions; a `YesNoQuestion` (text, `yesWhen`, `noWhen`) is answered with a probability; `DecisionResponse.isRefused(name)` must be checked before reading an answer. `decideAsync` fails for a model that does not implement `doDecideAsync`; OpenAI, Ollama and TypeSafe all implement it. Upstream `DecisionScoringModel` sends at most 20 questions per request.
- Compaction runs under the conversation lock and may block: `CompactionProcessor.blockingChatMemory` already keeps memory reads off the event loop. A view is reused until it exceeds the trigger again (`runtime/CompactingChatMemory.java:321-344`); a `degraded` view is never reused (`:425-427`).
- A pipeline hands each step the result of the previous one (`strategies/PipelineStrategy.java:45-51`), so `rolling-summary` summarizes stubs, not the original outputs.
- Benchmark (`samples/context-compaction/src/test/resources/conversations/outage.jsonl`): 81 messages, 17 tool outputs holding 25,216 of 34,514 characters, 13 of them over `min-chars`. Budget of the evaluation profiles: 6,000-token window, 1,000 reserved, trigger 4,000, target 3,000. Pruning every old output leaves 3,224 tokens (article).
- Only three of the nine recall questions depend on a fact that no user or assistant message states: commit `7c0de55` (`listDeployments`, turn 1, 1,461 chars), the old limit `128` (`queryLogs` and `diffConfig`, turns 2, 3 and 17) and the on-call `Aiko Tanaka` (`readRunbook`, turns 4 and 12). Keeping those three outputs whole adds about 900 tokens, above the trigger. In `incident.jsonl` and `trip-planning.jsonl` the assistant restates every expected fact, always in the turn of the tool call.
- A 300-character budget adds about 45 tokens per stub over the default, about 585 tokens for 13 stubs: roughly 3,800 tokens at the end of the replay, under the trigger.
- Every sample pins the last release in `quarkus-langchain4j.version`, rewritten at each release by `.github/workflows/hooks/pre-prepare-release.sh`. Release 2.0.0 contains the strategy SPI, the OpenAI decision model and the evaluation harness.
- The harness replays a conversation once per profile and asks each question `repeats` times to a model without tools (`testing/evaluation/evaluation-compaction/.../CompactionEvaluator.java`). `CompactionEvaluationReport.answers()` exposes every graded answer with its question and profile.

## 3. Design

1. **Configuration.** `CompactionConfig.Profile.ToolOutputPruning` gains `preview()`, an enum `PREFIX` (default) or `EXCERPTS`. `CompactionModelsConfig` gains a `toolOutputPruning()` group with `Optional<String> decisionModelName()`, documented like `summary.model-name`.
2. **Build step.** `CompactionProcessor` produces a `RequestDecisionModelBeanBuildItem` only when `decision-model-name` is set. With the property unset, the default decision model must exist by other means (an injection point, or `quarkus.langchain4j.decision-model.provider`); the documentation and the startup error say so.
3. **Model resolution.** `StrategyFactory` receives `@Any Instance<DecisionModel>` and, for a profile in `EXCERPTS` mode, selects the named model (`ModelName.Literal`) or the default one. Not resolvable: `CompactionException` naming the two ways to provide a model (E8). `PREFIX` profiles never touch the instance. The `@Inject` constructor of `ToolOutputPruningStrategy` (default profile bean) resolves the same way through a shared static method, as `RelevanceStrategy.select` does.
4. **Options.** `ToolOutputPruningStrategy.Options` gains an `excerpts` flag; the existing three- and four-argument constructors stay. A new constructor takes the `DecisionModel`.
5. **Flow in `compact`, excerpts mode.** A first pass collects the outputs to prune, exactly as today (older than `keep-last-turns`, not derived, at least `min-chars`). Each is looked up in `context.state(Strategies.TOOL_OUTPUT_PRUNING)` under the key tool call id plus a hash of the text. Misses are judged together (step 6), successes are stored, and a second pass writes the stubs. After the pass, keys of outputs no longer in the conversation are removed, as `RelevanceStrategy.java:94-99` does for embeddings.
6. **Judging.** A new package-private class in `strategies` (working name `ToolOutputExcerpts`) holds the chunking, the requests and the selection. For each output: chunks of at most `previewChars / 2` characters (E6); one request per 20 chunks; the input is plain text with labelled lines (goal, user message, tool name and arguments, assistant reply of the turn), each part capped at 2,000 characters; each question is a `YesNoQuestion` whose text ends with the chunk, with `yesWhen` "it states an identifier, a name, a number, a date, a status or a constraint that the assistant's reply does not state" and `noWhen` "it is formatting, boilerplate, or repeats the assistant's reply". All requests of the compaction go out with `decideAsync`, then each future is joined in a loop (E10).
7. **Selection and stub.** E7. Selected chunks are joined with ` … `, line breaks replaced by spaces: `[Output of X pruned (N chars). Excerpts: a … b]`, or `[Output of X pruned (N chars).]` when nothing qualifies, followed by the retrieval hint as today. The message is still created with `CompactionMessages.replaceToolResult(..., KIND_PRUNED)` and the full output still goes to the archive.
8. **Failures.** E9. One failed request fails its output only. The note reads like `excerpt selection failed for 2 outputs (<message>), used the prefix`; the success note adds the number of outputs judged and of requests sent.
9. **Unchanged.** `PREFIX` mode produces byte-identical stubs. The default pipeline, `Strategies`, the Dev UI processor and the harness are not touched; `description()` mentions the mode.

## 4. Tests

- Runtime, chunking and selection: pretty-printed JSON, one long compact line, plain log lines; no chunk over the limit; threshold, budget, original order, refused question, nothing selected.
- Runtime, strategy with a recording stub `DecisionModel` in `Fixtures` (next to `RecordingSummarizer`): the excerpt is in the stub; protected turns and small outputs are untouched; the request carries the goal, the turn and the chunk; a second compaction sends no request; a failing model gives the prefix stub and a note, and the next compaction retries; an output whose stub would not be shorter stays whole; removed outputs leave the cache; `CompactionInvariants.violations` is empty.
- Runtime, existing suites: an excerpts entry in `StrategyPropertiesTest` and `DatasetCompactionTest`, so the mode inherits the invariant and property checks.
- Deployment (`QuarkusExtensionTest`, `FakeModel` plus a stub `DecisionModel` bean): the chat model receives the stub with the excerpt; a second test names the model with `decision-model-name` and a `@ModelName` stub; `MissingDecisionModelTest` asserts the startup failure and its message.
- Run the module tests in one reactor with core (`-pl context-compaction/runtime,context-compaction/deployment -am`), to avoid stale snapshot jars.

## 5. Evaluation in the sample

1. **Profiles** in `application.properties`, test mode only, same budget as the published ones:
   - `tool-output-prefix-300`: `strategy=tool-output-pruning`, `preview-chars=300`.
   - `tool-output-excerpts`: the same plus `preview=excerpts`.
   - `tool-output-digest`: `strategy=tool-output-digest`.
   - `pipeline-excerpts`: the published `pipeline` profile plus `preview=excerpts` and `preview-chars=300`.
   - Decision model: `%test.quarkus.langchain4j.compaction.tool-output-pruning.decision-model-name=excerpts` and `%test.quarkus.langchain4j.openai.excerpts.api-key=${QUARKUS_LANGCHAIN4J_OPENAI_API_KEY:}`, model name left to the provider default.
2. **Digest strategy** in `src/test`: `@ApplicationScoped @Identifier("tool-output-digest")`, same selection of outputs as pruning (last 2 turns kept, 200 characters minimum), one call to the `summarizer` chat model per output with the same local context as E5, asking for the facts a later turn could need in under 300 characters. The result is cached in `context.state` and placed in the stub as `Digest: ...`. Calls are sequential, so its compaction time is an upper bound.
3. **Test.** The four names join the `profiles` of `StrategyEvaluationTest`. The summary gains a "Tool-only recall" column: the mean grade of the answers to the three questions of section 2, per profile. The class Javadoc and the README section "Comparing the strategies" describe the new rows, the snapshot requirement and the gate.
4. **Run.** Install the snapshot of `context-compaction/deployment`, `testing/evaluation/evaluation-compaction` and `model-providers/openai/openai-vanilla/deployment` with `-am -DskipTests`, then in the sample: `mvn test -Dtest=StrategyEvaluationTest -Devaluate-strategies=true -Dquarkus-langchain4j.version=999-SNAPSHOT`. The new rows add roughly 250 model calls: answers, grading, about 30 decision requests and 13 digests.
5. **Reading the result.** Apply E15 to `StrategyEvaluationTest-summary.md`: tool-only recall of `tool-output-excerpts` against `tool-output-prefix-300` (one question is 33 points), token savings of both, and the "Latency max" column. Each profile is replayed once, so a decision-based row has its own run-to-run variance on top of the half question of grading noise the article reports; a result at the edge of the gate needs a second run. `pipeline-excerpts` is informative only: its larger stubs also change how often the summary step runs.

## 6. Documentation

`context-compaction.adoc`: the `tool-output-pruning` row of "Choosing a strategy" and the sentence listing which strategies call a model; in "Tool output pruning", the `preview` option, a configuration example with the decision model, what the model is shown and asked, the one-off cost per output, the behaviour on failure, and two limits (the decision model must support `decideAsync`; the text of a chunk is part of the question, so an output can argue for its own excerpt, bounded by the budget); in "Current limitations", excerpts are cached in memory and judged again after a restart or an eviction. The generated configuration reference under `docs/modules/ROOT/pages/includes` is regenerated by the build. The sample README is covered in section 5.

## 7. Order of work

1. Configuration, build step and model resolution. Verify: `MissingDecisionModelTest` passes and the existing module tests still pass.
2. Chunking, selection and the strategy flow. Verify: the runtime tests of section 4.
3. Deployment tests, then documentation.
4. Sample: profiles, digest strategy, summary column, README. Verify: the sample compiles against the snapshot, and `CompactionEvaluationTest` still starts against 2.0.0.
5. One decision request by hand to confirm the API key reaches the Decisions API, then the evaluation run and the gate.

## 8. Facts to verify during implementation

- The sample's API key has access to the OpenAI Decisions API (public beta), and a named OpenAI configuration holding only `api-key` yields a decision model with the default model name.
- A `%test.` value of the build-time `decision-model-name` property is honoured in a `@QuarkusTest`.
- The Decisions API accepts 20 questions per request. No limit is stated in `OpenAiDecisionModel` 1.24.0; lower the batch size if it rejects.
- ArC keeps the decision model bean when its only consumer is the `Instance<DecisionModel>` lookup of `StrategyFactory`.
- Joining `decideAsync` futures on the calling worker thread is safe with the Quarkus OpenAI client, including for streaming AI services.
- Against 2.0.0 the unknown `preview` and `decision-model-name` keys only log a warning, so the existing sample tests keep starting.
- With 300-character stubs no step of the replay exceeds the usable window of 5,000 tokens. If a `CompactionException` appears, lower the budget of all three arms together.

## 9. Out of scope, and one thing noticed

- Not in this plan: harness changes, new recall questions, JSON-aware chunking, a configurable threshold, a built-in digest mode, judging again as the conversation grows, and evaluating `retrieval=tool` (the harness asks its questions to a model without tools).
- Noticed, not touched: in `prefix` mode a large `preview-chars` can produce a stub longer than a small output (a 250-character output with a 300-character preview). No output of the outage conversation is in that range, so the control row is not affected.

## 10. Implementation status (2026-12-01)

Sections 3, 4 and 6 and the sample changes of section 5 are implemented in the working tree, uncommitted. The evaluation was run on 2026-12-01 with stand-in decision models, because the OpenAI Decisions API could not be reached: section 11. The gate (E15) is not met. The selection was then reworked twice and evaluated with a hosted decision model: section 12. The gate is still not met.

- **Tests.** `context-compaction/runtime`: 163 pass, with `ToolOutputExcerptsTest` and the excerpts entries of the property and dataset tests. `context-compaction/deployment`: 25 pass, with `ToolOutputExcerptsTest`, `ToolOutputExcerptsNamedModelTest` and `MissingDecisionModelTest`.
- **Section 8, verified** with a dummy API key, so every model call fails after the start: the `%test.` build-time `decision-model-name` is honoured; a named OpenAI configuration holding only `api-key` yields the decision model, and its requests reach OpenAI; ArC keeps the bean; against the snapshot the 14 profiles start, and the excerpts profiles fall back to the prefix as E9 says; against 2.0.0 the sample still starts, and `CompactionEvaluationTest` fails on the key only; the replay with 300-character stubs raises no `CompactionException`.
- **Section 8, not verified:** access of a funded key to the OpenAI Decisions API, and the time a compaction takes with it. 20 questions per request do not fit every decision model: section 11.
- **OpenAI Decisions API not reached.** `QUARKUS_LANGCHAIN4J_OPENAI_API_KEY` is not set in the shell, and the one decision request sent with `OPENAI_API_KEY` returned `429 insufficient_quota` (no credits). With a funded key, run the commands of section 5.4 and read the summary as in 5.5.

Deviations from the design:

1. The cache cleanup of step 5 is skipped when the strategy receives stubs it wrote earlier (a pipeline listing it twice): it is then not looking at the original history, and would forget every excerpt.
2. Outputs with the same tool call id and the same text are judged once (providers without tool call ids, repeated calls).
3. The budget counts the characters of the kept chunks only, not the separators nor the wording of the stub, as `preview-chars` does for the prefix.
4. The "stub not shorter" rule also covers the prefix stub used after a failure. The output is archived before the check, so an output kept whole can have an archive entry.
5. Nothing caps the number of requests of one output: with a 300-character budget, 100,000 characters take about 34 concurrent requests. The guide says so; a cap would be a new decision.
6. The digest strategy does not handle a failing model: the memory falls back to `token-window`, reported as a fallback. Evaluation only.
7. Regenerating the configuration reference also rewrote the includes of unrelated modules, from stale local build outputs. Only the three context compaction files were kept.

## 11. Evaluation (2026-12-01)

### Setup

The evaluation ran from copies of the sample outside the repository: the sample is unchanged. The reports, the decision logs and the patches that turn the sample into each copy are in `samples/context-compaction/target/compaction-evaluation-enmaas` (ignored by git, removed by `mvn clean`).

- **Chat models** through the EnMaaS gateway, configured as in `langchain4j-pr-reviewer`: `base-url=${ENMAAS_BASE_URL}`, the key from `ENMAAS_KEY`, `chat-model.mode=chat-completion`. Answers and grading use `gpt-5.6-luna` at medium effort, summaries and digests `gpt-5.4-nano` at low effort. The `temperature=0` lines are removed, these models reject them. The numbers are therefore not comparable with the published ones (`gpt-4.1`, `gpt-4.1-mini`).
- **The gateway** routes `/models`, `/chat/completions` and `/responses` only. It has no `/decisions`, no `gpt-6-luna-decision` model and no `/embeddings`, so `relevance` ran on its lexical fallback.
- **Decision models**, since none is served by the gateway:
  - `tev1:0.8b` on the local System One server, through `quarkus-langchain4j-typesafe`: the decision model of the PR reviewer.
  - `ChatDecisionModel`, a test-only `DecisionModel` over the chat completions of the gateway. Mode `json`: one chat request per decision request, the model writes one probability per question (`gpt-6-luna`). Mode `logprobs`: one chat request per question, the probability is the one of the token "yes" (`gpt-5.4-nano`, `gpt-4o-mini`; the luna models return no log-probabilities).
- The OpenAI and TypeSafe keys of the shell were not used: the session was not allowed to.

### Results

`tool-output-excerpts` against `tool-output-prefix-300`, outage conversation, 3 repeats per question:

| Decision model | Tool-only recall, control | Tool-only recall, excerpts | Recall, control | Recall, excerpts | Latency max |
| --- | ---: | ---: | ---: | ---: | ---: |
| `tev1:0.8b`, local, typesafe | 39% | 50% | 80% | 83% | 29.0 s |
| `gpt-6-luna`, `json` | 33% | 33% | 78% | 78% | 8.2 s |
| `gpt-5.4-nano`, `logprobs` | 33% | 44% | 78% | 81% | 10.1 s |
| `gpt-4o-mini`, `logprobs`, run 1 | 33% | 83% | 78% | 94% | 10.4 s |
| `gpt-4o-mini`, `logprobs`, run 2 | 33% | 83% | 78% | 94% | 10.8 s |

Token savings are 46% for both rows in every run. `pipeline-excerpts` reached 33% to 50% of tool-only recall (the `pipeline` row of the full run: 50%).

Full table of the `gpt-6-luna` run:

| Strategy | Token savings | Recall | Tool-only recall | Compactions | Latency total | Latency max |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| full-history | 0% | 100% | 100% | 0 | 0 ms | 0 ms |
| token-window | 49% | 46% | 83% | 3 | 2 ms | 2 ms |
| message-window | 50% | 35% | 50% | 4 | 0 ms | 0 ms |
| tool-output-pruning | 49% | 70% | 11% | 4 | 1 ms | 1 ms |
| rolling-summary | 51% | 74% | 44% | 3 | 17085 ms | 6763 ms |
| anchored-summary | 45% | 83% | 67% | 4 | 24432 ms | 7455 ms |
| time-decay | 44% | 89% | 67% | 6 | 13567 ms | 6965 ms |
| relevance (lexical) | 44% | 67% | 67% | 9 | 23069 ms | 4049 ms |
| pipeline | 53% | 83% | 50% | 3 | 4516 ms | 4516 ms |
| tool-output-prefix-300 | 46% | 78% | 33% | 5 | 0 ms | 0 ms |
| tool-output-excerpts | 46% | 78% | 33% | 5 | 26449 ms | 8156 ms |
| tool-output-digest | 46% | 78% | 33% | 5 | 25907 ms | 8236 ms |
| pipeline-excerpts | 54% | 74% | 33% | 3 | 28994 ms | 10995 ms |
| no-history | 99% | 0% | 0% | 0 | 0 ms | 0 ms |

The latency of `relevance` includes the failed embedding calls.

### Reading (E15)

- **Recall: met with one decision model of four.** `gpt-4o-mini` gains 50 points twice (one question and a half). The three others gain 0 to 11 points, under the 33 points of the gate.
- **Savings: met**, identical to the control.
- **Latency: not met.** The worst compaction takes 8 to 29 seconds. For the three chat stand-ins this is the time of chat completions, not of a decision endpoint. The one real decision model, `tev1:0.8b`, takes 29 seconds.
- **The gate is not met.** It is not a clean negative for the intended setup either: the OpenAI Decisions API was never reached.

### Findings

1. **The question does not rank.** Most chunks of a tool output state a fact the reply does not state: `gpt-6-luna` rates 287 of 369 chunks at about 1.0, and `gpt-4o-mini` rates 60 of the 61 chunks of the log output at 0.5 or more. Two chunks fit in 300 characters, so the choice falls on small differences between qualifying chunks, or on their order when they tie. No model can know which fact a later question needs.
2. **The commit is never kept.** In the deployments list the chunks with the image digests score higher than the line with `7c0de55`, for both `logprobs` models. The partial marks on that question come from the excerpts not showing the commit of the first deployment, which the prefix shows and the answer then cites.
3. **The on-call engineer is kept by `gpt-4o-mini` only** (0.99). `gpt-5.4-nano` gives its chunk 0.25 to 0.33, and `tev1:0.8b` never judged the runbook, see finding 5. This is the whole gain of `gpt-4o-mini` beyond the partial marks of finding 2.
4. **Only two of the three tool-only questions can show a gain.** `128` is at offset 169 of the `diffConfig` output, so the 300-character control keeps it; the default 120-character preview does not (`tool-output-pruning`: 11%). The largest possible gain over the control is 67 points.
5. **20 questions per request do not fit `tev1:0.8b`.** Its server rejects prompts over 2,050 tokens ("input is never truncated"), and its token counts suggest one prompt per question, each holding the whole request. Excerpt selection failed for 8 of the 13 outputs, which kept the prefix as E9 says. `MAX_QUESTIONS` follows LangChain4j's `DecisionScoringModel`, which assumes a large context.
6. **The digest is no better than the prefix** with `gpt-5.4-nano` as its writer: 33%, and its answers cite the commit of the first deployment.
7. **In the pipeline the excerpts do not survive.** With `gpt-4o-mini` the pruning step of `pipeline-excerpts` kept the on-call engineer (0.99 to 1.0), and the answers still miss it: the summary step then folded the old turns, stubs included.
8. **E9 held under real failures.** During one run the gateway answered some decision requests with 408 and 400 pages: the outputs kept the prefix and the replay went on. That run is not in the table: one of its answer calls later failed on the same 400 page.

### Still open

- Recall and latency with a hosted decision model (OpenAI `gpt-6-luna` on the Decisions API, TypeSafe `jev`): needs a funded OpenAI key, or the permission to use `TYPESAFE_API_KEY`.
- Whether to continue. The two changes the results point to are a question that ranks chunks instead of qualifying them, and requests sized for the decision model in use. Both are new decisions.
- The question sets stay exactly as they are, development-only additions included (decided on 2026-12-01: they are the baseline of every benchmark). A rework is therefore judged on the published protocol alone, where only the commit and the on-call engineer can show a gain.

## 12. Rework (2026-12-01)

Decided after section 11: rework the question and the size of the requests. The question sets are frozen, so each attempt had its wording fixed in advance, a check that needs no questions, then the published protocol. During the rework the hosted TypeSafe model (`jev-latest`, through `quarkus-langchain4j-typesafe`, as in the PR reviewer) was allowed: it is the first hosted decision model of this evaluation. The answers still come from `gpt-5.6-luna` through EnMaaS.

### The two attempts

1. **A yes/no question anchored on the reply.** "Does this excerpt give a detail of something the assistant's reply mentions, which the reply itself leaves out?", one question per chunk, requests of 4,000 characters.
2. **A choice.** "Which excerpt gives the most important detail of something the assistant's reply mentions, which the reply itself leaves out?", the chunks as options, plus "none of them". This is what the working tree holds.

### The check without questions

Share of the chunks that qualify (probability or score of at least 0.5), on the tool outputs of the three conversations:

| Decision model | Question | All | Outage | Incident | Trip planning |
| --- | --- | ---: | ---: | ---: | ---: |
| `gpt-6-luna`, `json` | first design | 92% | 84% | 95% | 97% |
| `gpt-6-luna`, `json` | yes/no on the reply | 85% | 75% | 94% | 82% |
| `gpt-4o-mini`, `logprobs` | first design | 50% | 72% | 27% | 64% |
| `gpt-4o-mini`, `logprobs` | yes/no on the reply | 88% | 79% | 95% | 87% |
| `jev-latest` | first design (replica of its requests) | | 96% | | |
| `jev-latest` | yes/no on the reply | 71% | 76% | 72% | 61% |
| `jev-latest` | choice | 12% | 10% | 8% | 23% |

The yes/no question on the reply does not rank either: nearly every chunk is about something the reply mentions. Its run with the stand-ins was skipped, as stated before the check. The choice ranks.

### Results

`tool-output-excerpts` against `tool-output-prefix-300`, outage conversation, 3 repeats per question:

| Decision model | Question | Tool-only recall, control | Tool-only recall, excerpts | Recall, control | Recall, excerpts | Savings, control | Savings, excerpts | Latency max |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `jev-latest` | yes/no on the reply | 33% | 33% | 78% | 78% | 46% | 46% | 1.5 s |
| `jev-latest` | choice | 33% | 44% | 78% | 81% | 46% | 47% | 1.2 s |
| `jev-latest` | choice, full table | 33% | 50% | 78% | 83% | 46% | 47% | 0.6 s |
| `tev1:0.8b`, local | choice | 33% | 50% | 78% | 83% | 46% | 46% | 16.7 s |

With the choice the commit question gets partial marks: the nine answers name the release without its commit, eight graded partial and one wrong, where the control cites the commit of the first deployment. The on-call engineer is never found. The first choice run predates the limit of 25 chunks per request; the two others ran the code of the working tree. `pipeline-excerpts` reached 44% to 50% with the choice, `pipeline` 44%.

Full table with `jev-latest` and the choice, the code of the working tree:

| Strategy | Token savings | Recall | Tool-only recall | Compactions | Latency total | Latency max |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| full-history | 0% | 100% | 100% | 0 | 0 ms | 0 ms |
| token-window | 49% | 48% | 78% | 3 | 1 ms | 1 ms |
| message-window | 50% | 37% | 50% | 4 | 0 ms | 0 ms |
| tool-output-pruning | 49% | 70% | 11% | 4 | 1 ms | 1 ms |
| rolling-summary | 51% | 85% | 67% | 3 | 16474 ms | 6835 ms |
| anchored-summary | 44% | 81% | 67% | 5 | 34309 ms | 8812 ms |
| time-decay | 44% | 85% | 67% | 6 | 10619 ms | 5849 ms |
| relevance (lexical) | 44% | 69% | 67% | 9 | 23963 ms | 4157 ms |
| pipeline | 52% | 81% | 44% | 3 | 5123 ms | 5123 ms |
| tool-output-prefix-300 | 46% | 78% | 33% | 5 | 0 ms | 0 ms |
| tool-output-excerpts | 47% | 83% | 50% | 4 | 1648 ms | 613 ms |
| tool-output-digest | 46% | 78% | 33% | 5 | 28067 ms | 9209 ms |
| pipeline-excerpts | 52% | 70% | 44% | 3 | 5815 ms | 5121 ms |
| no-history | 99% | 0% | 0% | 0 | 0 ms | 0 ms |

### Reading (E15)

- **Recall: not met.** The choice gains 11 and 17 points with `jev-latest`, 17 with `tev1:0.8b`: half a question at best, where the gate asks for one.
- **Savings: met.**
- **Latency: at the bar with a hosted decision model.** The worst compaction took 0.6 and 1.2 seconds with `jev-latest`. `tev1:0.8b` on this machine takes 17 seconds.

### What the choice keeps

The model's choices are sensible and are not what the questions ask. In the deployments list `jev-latest` prefers the changes of v4.18.1, the release the reply blames (scores 0.74 and 0.67), to the line with its commit (0.35). In the runbook it prefers steps 3 and 4 of the first steps (0.88) and the known issues (0.73) to the on-call engineer (0.22). The commit and the on-call engineer are details the turn never discussed: with the turn alone, nothing tells them from the other details of the output. The summaries that keep the commit read the following turns too.

### State of the working tree

- `ToolOutputExcerpts` asks one choice question per request. A chunk is scored by its probability over the sum of its probability and the one of "none of them", which compares chunks of different requests, and is kept from 0.5, the best first, within `preview-chars`. This replaces the yes/no question of section 3, the threshold on its probability and the 20 questions per request.
- A request holds at most 4,000 characters and 25 chunks (the System One API accepts 26 options). The description of the turn is cut part by part: goal 500, request 500, arguments 200, reply 800 characters.
- The output of a turn without an assistant reply keeps the prefix, without a request. An answer without probabilities is a failed request.
- Tests: `context-compaction/runtime` 167 pass, `context-compaction/deployment` 25 pass. The guide describes the choice.
- Known limits: 4,000 characters of hashes came to 2,107 tokens, over the 2,050 of `tev1:0.8b`, so one of the 13 outputs kept the prefix there. An output of 100,000 characters still sends about 40 requests at once.

### Still open

- Whether the mode stays. On this benchmark it does not earn its decision model: three formulations, one hosted and one local decision model, and no gain of a full question.
- The OpenAI Decisions API was still never reached.

