package io.quarkiverse.langchain4j.compaction.strategies;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.decision.request.ChoiceQuestion;
import dev.langchain4j.model.decision.request.DecisionRequest;
import dev.langchain4j.model.decision.request.TextInput;
import io.quarkiverse.langchain4j.compaction.CompactionException;
import io.quarkiverse.langchain4j.compaction.CompactionInvariants;
import io.quarkiverse.langchain4j.compaction.CompactionMessages;
import io.quarkiverse.langchain4j.compaction.Fixtures;
import io.quarkiverse.langchain4j.compaction.ToolOutputArchive;
import io.quarkiverse.langchain4j.compaction.runtime.InMemoryToolOutputArchive;

/**
 * Tool output pruning with {@code preview=excerpts}: the chunking, the selection, and what the strategy asks the
 * decision model and does with its answers.
 */
class ToolOutputExcerptsTest {

    private static final String DEPLOYMENTS = """
            {
             "service": "payments-api",
             "deployments": [
              {
               "version": "v4.18.0",
               "at": "12:47",
               "author": "lena.k",
               "commit": "a91f3c2",
               "changes": ["Add idempotency key to refund endpoint"]
              },
              {
               "version": "v4.18.1",
               "at": "13:58",
               "author": "omar.s",
               "commit": "7c0de55",
               "changes": ["Replace card vault HTTP client with pooled client"]
              }
             ]
            }""";

    private static final String RUNBOOK = """
            Runbook card-vault
            Purpose: tokenizes card numbers for the payment services.
            Dependencies: hsm-gateway, vault-db, audit-stream.
            Escalation: page the on-call engineer, Aiko Tanaka, then the team lead.
            Restart: drain the node, restart the service, check health.
            Known issues: pool exhaustion under bursts of traffic.""";

    private static final String LOGS = "ERROR timeout calling card-vault " + "x".repeat(300);

    private final ToolOutputArchive archive = new InMemoryToolOutputArchive();

    private ToolOutputPruningStrategy strategy(int previewChars, Fixtures.RecordingDecisionModel model) {
        return new ToolOutputPruningStrategy(new ToolOutputPruningStrategy.Options(2, 200, previewChars, false, true),
                archive, model);
    }

    /**
     * Two old turns with a tool output each, then two recent turns, the first one with a tool output.
     */
    private static List<ChatMessage> history() {
        List<ChatMessage> messages = new ArrayList<>();
        messages.add(Fixtures.SYSTEM);
        messages.add(UserMessage.from("Checkout fails since the last release, find out why."));
        messages.add(AiMessage.from(Fixtures.request("d1", "listDeployments", "{\"service\":\"payments-api\"}")));
        messages.add(ToolExecutionResultMessage.from("d1", "listDeployments", DEPLOYMENTS));
        messages.add(AiMessage.from("The last release went out at 13:58."));
        messages.add(UserMessage.from("Who is on call for the card vault?"));
        messages.add(AiMessage.from(Fixtures.request("r1", "readRunbook", "{\"name\":\"card-vault\"}")));
        messages.add(ToolExecutionResultMessage.from("r1", "readRunbook", RUNBOOK));
        messages.add(AiMessage.from("The runbook gives the escalation path."));
        messages.add(UserMessage.from("Any errors in the logs?"));
        messages.add(AiMessage.from(Fixtures.request("l1", "queryLogs", "{}")));
        messages.add(ToolExecutionResultMessage.from("l1", "queryLogs", LOGS));
        messages.add(AiMessage.from("Timeouts on the card vault."));
        messages.add(UserMessage.from("thanks"));
        messages.add(AiMessage.from("You're welcome."));
        return messages;
    }

    private static List<ToolExecutionResultMessage> toolResults(List<ChatMessage> messages) {
        List<ToolExecutionResultMessage> results = new ArrayList<>();
        for (ChatMessage message : messages) {
            if (message instanceof ToolExecutionResultMessage result) {
                results.add(result);
            }
        }
        return results;
    }

    private static boolean anyContains(List<String> notes, String text) {
        for (String note : notes) {
            if (note.contains(text)) {
                return true;
            }
        }
        return false;
    }

    private static String input(DecisionRequest request) {
        return ((TextInput) request.input()).text();
    }

    private static ChoiceQuestion question(DecisionRequest request) {
        assertThat(request.questions()).hasSize(1);
        return (ChoiceQuestion) request.questions().values().iterator().next();
    }

    /**
     * The size of a request: the description of the turn, the question and its options.
     */
    private static int chars(DecisionRequest request) {
        ChoiceQuestion question = question(request);
        int chars = input(request).length() + question.text().length();
        for (Map.Entry<String, String> option : question.options().entrySet()) {
            chars += option.getKey().length() + option.getValue().length();
        }
        return chars;
    }

    @Test
    void packsLinesIntoChunks() {
        List<String> chunks = ToolOutputExcerpts.chunk(DEPLOYMENTS, 60);

        assertThat(chunks).hasSizeGreaterThan(3);
        for (String chunk : chunks) {
            assertThat(chunk.length()).isLessThanOrEqualTo(60);
            assertThat(chunk).doesNotContain("\n");
        }
        // short lines are packed together
        assertThat(chunks.getFirst()).isEqualTo("{ \"service\": \"payments-api\", \"deployments\": [ {");
        // nothing is lost
        assertThat(String.join("", chunks).replaceAll("\\s", "")).isEqualTo(DEPLOYMENTS.replaceAll("\\s", ""));
    }

    @Test
    void cutsALongLineAfterASeparator() {
        StringBuilder json = new StringBuilder("{");
        for (int i = 0; i < 100; i++) {
            json.append("\"key").append(i).append("\":").append(i).append(',');
        }
        json.append("\"last\":true}");

        List<String> chunks = ToolOutputExcerpts.chunk(json.toString(), 80);

        assertThat(chunks).hasSizeGreaterThan(10);
        for (int i = 0; i < chunks.size(); i++) {
            assertThat(chunks.get(i).length()).isLessThanOrEqualTo(80);
            if (i < chunks.size() - 1) {
                assertThat(chunks.get(i)).endsWith(",");
            }
        }
        assertThat(String.join("", chunks)).isEqualTo(json.toString());
    }

    @Test
    void cutsAtTheLimitWithoutSeparator() {
        List<String> chunks = ToolOutputExcerpts.chunk("x".repeat(250), 100);

        assertThat(chunks).containsExactly("x".repeat(100), "x".repeat(100), "x".repeat(50));
    }

    @Test
    void keepsTheMostProbableChunksInTheOrderOfTheOutput() {
        List<String> chunks = List.of("a".repeat(10), "b".repeat(10), "c".repeat(10), "d".repeat(10));
        double[] probabilities = { 0.9, 0.4, 0.6, 0.95 };

        // d then a fill the budget; they do not follow each other in the output
        assertThat(ToolOutputExcerpts.pick(chunks, probabilities, 20)).isEqualTo("aaaaaaaaaa … dddddddddd");
        // b is under the threshold whatever the budget; c and d follow each other
        assertThat(ToolOutputExcerpts.pick(chunks, probabilities, 100)).isEqualTo("aaaaaaaaaa … cccccccccc dddddddddd");
    }

    @Test
    void skipsAChunkThatDoesNotFitAndKeepsASmallerOne() {
        List<String> chunks = List.of("a".repeat(15), "b".repeat(15), "c".repeat(5));
        double[] probabilities = { 0.9, 0.8, 0.7 };

        assertThat(ToolOutputExcerpts.pick(chunks, probabilities, 20)).isEqualTo("aaaaaaaaaaaaaaa … ccccc");
    }

    @Test
    void keepsNothingUnderTheThreshold() {
        List<String> chunks = List.of("a".repeat(10), "b".repeat(10));
        double[] probabilities = { 0.49, 0.1 };

        assertThat(ToolOutputExcerpts.pick(chunks, probabilities, 100)).isEmpty();
    }

    @Test
    void previewsTheExcerptsTheModelSelects() {
        Fixtures.RecordingDecisionModel model = new Fixtures.RecordingDecisionModel()
                .yes("7c0de55", 0.9).yes("Aiko Tanaka", 0.8);
        List<ChatMessage> history = history();
        Fixtures.TestContext context = Fixtures.context(10_000);

        List<ChatMessage> view = strategy(120, model).compact(history, context);

        List<ToolExecutionResultMessage> results = toolResults(view);
        assertThat(results).hasSize(3);
        assertThat(results.get(0).text())
                .startsWith("[Output of listDeployments pruned (" + DEPLOYMENTS.length() + " chars). Excerpts: ")
                .contains("\"commit\": \"7c0de55\"").doesNotContain("a91f3c2").doesNotContain("Preview").endsWith("]");
        assertThat(results.get(1).text()).contains("Excerpts: ").contains("Aiko Tanaka").doesNotContain("Restart");
        assertThat(CompactionMessages.kind(results.get(0))).isEqualTo(CompactionMessages.KIND_PRUNED);
        assertThat(CompactionMessages.kind(results.get(1))).isEqualTo(CompactionMessages.KIND_PRUNED);
        // the output of a recent turn is kept
        assertThat(results.get(2).text()).isEqualTo(LOGS);
        // the full outputs are archived as with the prefix
        assertThat(archive.get("test", "d1")).contains(DEPLOYMENTS);
        assertThat(archive.get("test", "r1")).contains(RUNBOOK);
        assertThat(anyContains(context.notes, "pruned 2 tool outputs")).isTrue();
        assertThat(anyContains(context.notes, "selected the excerpts of 2 tool outputs (2 decision requests)")).isTrue();
        assertThat(view).hasSameSizeAs(history);
        assertThat(CompactionInvariants.violations(history, view)).isEmpty();
    }

    @Test
    void tellsTheModelAboutTheTurnOfTheOutput() {
        Fixtures.RecordingDecisionModel model = new Fixtures.RecordingDecisionModel();

        strategy(120, model).compact(history(), Fixtures.context(10_000));

        assertThat(model.requests).hasSize(2);
        // the output of the first turn: its request is the goal of the conversation
        assertThat(input(model.requests.get(0))).isEqualTo("""
                User request: Checkout fails since the last release, find out why.
                Tool call: listDeployments {"service":"payments-api"}
                Assistant reply: The last release went out at 13:58.""");
        assertThat(input(model.requests.get(1))).isEqualTo("""
                Goal of the conversation: Checkout fails since the last release, find out why.
                User request: Who is on call for the card vault?
                Tool call: readRunbook {"name":"card-vault"}
                Assistant reply: The runbook gives the escalation path.""");
        // one question, whose options are the chunks in the order of the output, then "none"
        List<String> chunks = ToolOutputExcerpts.chunk(RUNBOOK, 60);
        ChoiceQuestion question = question(model.requests.get(1));
        assertThat(question.text()).isEqualTo(ToolOutputExcerpts.QUESTION);
        List<String> options = new ArrayList<>(question.options().values());
        assertThat(options).hasSize(chunks.size() + 1);
        assertThat(options.subList(0, chunks.size())).isEqualTo(chunks);
        assertThat(question.options()).containsEntry(ToolOutputExcerpts.NONE, ToolOutputExcerpts.NONE_DESCRIPTION);
        assertThat(options.getLast()).isEqualTo(ToolOutputExcerpts.NONE_DESCRIPTION);
    }

    @Test
    void judgesAnOutputOnce() {
        Fixtures.RecordingDecisionModel model = new Fixtures.RecordingDecisionModel().yes("7c0de55", 0.9);
        ToolOutputPruningStrategy strategy = strategy(120, model);
        List<ChatMessage> history = history();
        Fixtures.TestContext context = Fixtures.context(10_000);

        List<ChatMessage> first = strategy.compact(history, context);
        // the conversation goes on: the output of the logs is now old
        history.add(UserMessage.from("one more thing"));
        history.add(AiMessage.from("Sure."));
        List<ChatMessage> second = strategy.compact(history, context);

        // only the new old output is judged
        assertThat(model.requests).hasSize(3);
        assertThat(input(model.requests.get(2))).contains("Tool call: queryLogs");
        assertThat(toolResults(second).get(0)).isEqualTo(toolResults(first).get(0));
        assertThat(toolResults(second).get(1)).isEqualTo(toolResults(first).get(1));
    }

    @Test
    void stubHasNoPreviewWhenNothingIsWorthKeeping() {
        List<ChatMessage> view = strategy(120, new Fixtures.RecordingDecisionModel()).compact(history(),
                Fixtures.context(10_000));

        assertThat(toolResults(view).get(0).text())
                .isEqualTo("[Output of listDeployments pruned (" + DEPLOYMENTS.length() + " chars).]");
    }

    @Test
    void aRefusedQuestionKeepsNoneOfItsChunks() {
        Fixtures.RecordingDecisionModel model = new Fixtures.RecordingDecisionModel()
                .yes("7c0de55", 0.9).yes("Aiko Tanaka", 0.8).refusing("7c0de55");

        List<ChatMessage> view = strategy(120, model).compact(history(), Fixtures.context(10_000));

        // the question about the deployments is refused, the one about the runbook is not
        assertThat(toolResults(view).get(0).text())
                .isEqualTo("[Output of listDeployments pruned (" + DEPLOYMENTS.length() + " chars).]");
        assertThat(toolResults(view).get(1).text()).contains("Excerpts: ").contains("Aiko Tanaka");
    }

    @Test
    void previewsThePrefixWhenTheModelFailsAndRetries() {
        Fixtures.RecordingDecisionModel model = new Fixtures.RecordingDecisionModel().yes("7c0de55", 0.9);
        model.failures = 1;
        ToolOutputPruningStrategy strategy = strategy(120, model);
        List<ChatMessage> history = history();
        Fixtures.TestContext context = Fixtures.context(10_000);

        List<ChatMessage> view = strategy.compact(history, context);

        // the first output is pruned as without a decision model, the second one is not affected
        assertThat(toolResults(view).get(0).text())
                .startsWith("[Output of listDeployments pruned (" + DEPLOYMENTS.length() + " chars). Preview: { ");
        assertThat(toolResults(view).get(1).text()).doesNotContain("Preview");
        assertThat(anyContains(context.notes,
                "excerpt selection failed for 1 tool outputs (decision model unavailable), used the prefix")).isTrue();
        assertThat(context.degraded).isFalse();
        assertThat(CompactionInvariants.violations(history, view)).isEmpty();

        // the next compaction judges the failed output again, and only that one
        List<ChatMessage> retried = strategy.compact(history, context);

        assertThat(model.requests).hasSize(3);
        assertThat(toolResults(retried).get(0).text()).contains("Excerpts: ").contains("7c0de55");
    }

    @Test
    void previewsThePrefixWhenTheModelReportsNoProbability() {
        Fixtures.RecordingDecisionModel model = new Fixtures.RecordingDecisionModel().yes("7c0de55", 0.9);
        model.withoutProbabilities = true;
        Fixtures.TestContext context = Fixtures.context(10_000);

        List<ChatMessage> view = strategy(120, model).compact(history(), context);

        assertThat(toolResults(view).get(0).text())
                .startsWith("[Output of listDeployments pruned (" + DEPLOYMENTS.length() + " chars). Preview: { ");
        assertThat(anyContains(context.notes, "excerpt selection failed for 2 tool outputs"
                + " (the decision model did not report the probability of the options), used the prefix")).isTrue();
    }

    /**
     * @return a conversation whose first turn lists the given number of entries, one per line, and whose output is old
     */
    private static List<ChatMessage> entries(int count, int entryChars) {
        StringBuilder output = new StringBuilder();
        for (int i = 0; i < count; i++) {
            String entry = "entry " + i + " ";
            output.append(entry).append("v".repeat(entryChars - entry.length())).append('\n');
        }
        List<ChatMessage> history = new ArrayList<>();
        history.add(Fixtures.SYSTEM);
        history.add(UserMessage.from("list the entries"));
        history.add(AiMessage.from(Fixtures.request("e1", "listEntries", "{}")));
        history.add(ToolExecutionResultMessage.from("e1", "listEntries", output.toString()));
        history.add(AiMessage.from("Here they are."));
        history.add(UserMessage.from("thanks"));
        history.add(AiMessage.from("You're welcome."));
        return history;
    }

    @Test
    void sizesARequestInCharacters() {
        Fixtures.RecordingDecisionModel model = new Fixtures.RecordingDecisionModel().yes("entry 90 ", 0.9);
        Fixtures.TestContext context = Fixtures.context(100_000);

        // 100 chunks of 190 characters
        List<ChatMessage> view = new ToolOutputPruningStrategy(
                new ToolOutputPruningStrategy.Options(1, 200, 400, false, true), archive, model)
                .compact(entries(100, 190), context);

        // several requests, none over the limit, and none that could hold one more chunk
        assertThat(model.requests).hasSizeGreaterThan(2);
        int chunks = 0;
        for (int i = 0; i < model.requests.size(); i++) {
            DecisionRequest request = model.requests.get(i);
            assertThat(chars(request)).isLessThanOrEqualTo(ToolOutputExcerpts.MAX_REQUEST_CHARS);
            if (i < model.requests.size() - 1) {
                // one more chunk, its name and the room the strategy reserves for the longest names
                assertThat(chars(request) + 190 + 50).isGreaterThan(ToolOutputExcerpts.MAX_REQUEST_CHARS);
            }
            // every request offers "none" besides its chunks
            assertThat(question(request).options()).containsKey(ToolOutputExcerpts.NONE);
            chunks += question(request).options().size() - 1;
        }
        assertThat(chunks).isEqualTo(100);
        assertThat(anyContains(context.notes, "(" + model.requests.size() + " decision requests)")).isTrue();
        // an answer of a late request is matched with its chunk
        assertThat(toolResults(view).getFirst().text()).contains("Excerpts: entry 90 v");
    }

    @Test
    void offersAtMostTwentyFiveChunksInARequest() {
        Fixtures.RecordingDecisionModel model = new Fixtures.RecordingDecisionModel().yes("entry 55 ", 0.9);

        // 60 chunks of 40 characters: a request could hold them all
        List<ChatMessage> view = new ToolOutputPruningStrategy(
                new ToolOutputPruningStrategy.Options(1, 200, 80, false, true), archive, model)
                .compact(entries(60, 40), Fixtures.context(100_000));

        assertThat(model.requests).hasSize(3);
        assertThat(question(model.requests.get(0)).options()).hasSize(26);
        assertThat(question(model.requests.get(1)).options()).hasSize(26);
        assertThat(question(model.requests.get(2)).options()).hasSize(11);
        assertThat(toolResults(view).getFirst().text()).contains("Excerpts: entry 55 v");
    }

    @Test
    void cutsALongDescriptionToLeaveRoomForQuestions() {
        List<ChatMessage> history = new ArrayList<>();
        history.add(Fixtures.SYSTEM);
        history.add(UserMessage.from("goal " + "g".repeat(5000)));
        history.add(AiMessage.from("Understood."));
        history.add(UserMessage.from("request " + "r".repeat(5000)));
        history.add(AiMessage.from(Fixtures.request("d1", "listDeployments", "{\"filter\":\"" + "a".repeat(5000) + "\"}")));
        history.add(ToolExecutionResultMessage.from("d1", "listDeployments", DEPLOYMENTS));
        history.add(AiMessage.from("reply " + "y".repeat(5000)));
        history.add(UserMessage.from("thanks"));
        history.add(AiMessage.from("You're welcome."));
        Fixtures.RecordingDecisionModel model = new Fixtures.RecordingDecisionModel().yes("7c0de55", 0.9);

        List<ChatMessage> view = new ToolOutputPruningStrategy(
                new ToolOutputPruningStrategy.Options(1, 200, 120, false, true), archive, model)
                .compact(history, Fixtures.context(100_000));

        assertThat(model.requests).isNotEmpty();
        for (DecisionRequest request : model.requests) {
            // every part is there, cut
            assertThat(input(request)).contains("Goal of the conversation: goal ggg").contains("User request: request rrr")
                    .contains("Tool call: listDeployments {\"filter\":\"aaa").contains("Assistant reply: reply yyy");
            assertThat(input(request).length()).isLessThan(2200);
            assertThat(question(request).options().size()).isGreaterThan(2);
            assertThat(chars(request)).isLessThanOrEqualTo(ToolOutputExcerpts.MAX_REQUEST_CHARS);
        }
        assertThat(toolResults(view).getFirst().text()).contains("Excerpts: ").contains("7c0de55");
    }

    @Test
    void previewsThePrefixOfATurnWithoutReply() {
        // the assistant called the tool and never answered: there is no reply to judge the output against
        List<ChatMessage> history = new ArrayList<>();
        history.add(Fixtures.SYSTEM);
        history.add(UserMessage.from("list the deployments"));
        history.add(AiMessage.from(Fixtures.request("d1", "listDeployments", "{}")));
        history.add(ToolExecutionResultMessage.from("d1", "listDeployments", DEPLOYMENTS));
        history.add(UserMessage.from("thanks"));
        history.add(AiMessage.from("You're welcome."));
        Fixtures.RecordingDecisionModel model = new Fixtures.RecordingDecisionModel().yes("7c0de55", 0.9);
        Fixtures.TestContext context = Fixtures.context(10_000);

        List<ChatMessage> view = new ToolOutputPruningStrategy(
                new ToolOutputPruningStrategy.Options(1, 200, 120, false, true), archive, model).compact(history, context);

        assertThat(model.requests).isEmpty();
        assertThat(toolResults(view).getFirst().text())
                .startsWith("[Output of listDeployments pruned (" + DEPLOYMENTS.length() + " chars). Preview: { ");
        assertThat(anyContains(context.notes, "failed")).isFalse();
    }

    @Test
    void judgesIdenticalOutputsOnce() {
        List<ChatMessage> history = new ArrayList<>();
        history.add(Fixtures.SYSTEM);
        for (int i = 0; i < 2; i++) {
            history.add(UserMessage.from("read the runbook"));
            history.add(AiMessage.from(Fixtures.request(null, "readRunbook", "{\"name\":\"card-vault\"}")));
            history.add(ToolExecutionResultMessage.from((String) null, "readRunbook", RUNBOOK));
            history.add(AiMessage.from("Done."));
        }
        history.add(UserMessage.from("thanks"));
        history.add(AiMessage.from("You're welcome."));
        Fixtures.RecordingDecisionModel model = new Fixtures.RecordingDecisionModel().yes("Aiko Tanaka", 0.9);

        List<ChatMessage> view = new ToolOutputPruningStrategy(
                new ToolOutputPruningStrategy.Options(1, 200, 120, false, true), archive, model)
                .compact(history, Fixtures.context(10_000));

        assertThat(model.requests).hasSize(1);
        assertThat(toolResults(view).get(0).text()).contains("Aiko Tanaka");
        assertThat(toolResults(view).get(1).text()).isEqualTo(toolResults(view).get(0).text());
    }

    @Test
    void keepsAnOutputWhoseStubWouldNotBeShorter() {
        // every chunk is worth keeping and the budget holds them all: the stub would be longer than the output
        String output = "status=degraded; ".repeat(13);
        List<ChatMessage> history = new ArrayList<>();
        history.add(Fixtures.SYSTEM);
        history.add(UserMessage.from("is the API up?"));
        history.add(AiMessage.from(Fixtures.request("h1", "health", "{}")));
        history.add(ToolExecutionResultMessage.from("h1", "health", output));
        history.add(AiMessage.from("It is degraded."));
        history.add(UserMessage.from("thanks"));
        history.add(AiMessage.from("You're welcome."));
        Fixtures.RecordingDecisionModel model = new Fixtures.RecordingDecisionModel().yes("status", 0.9);
        Fixtures.TestContext context = Fixtures.context(10_000);

        List<ChatMessage> view = new ToolOutputPruningStrategy(
                new ToolOutputPruningStrategy.Options(1, 200, 300, false, true), archive, model).compact(history, context);

        assertThat(view).isEqualTo(history);
        assertThat(anyContains(context.notes, "pruned")).isFalse();
    }

    @Test
    void forgetsTheOutputsThatLeftTheConversation() {
        Fixtures.RecordingDecisionModel model = new Fixtures.RecordingDecisionModel();
        ToolOutputPruningStrategy strategy = strategy(120, model);
        List<ChatMessage> history = history();
        Fixtures.TestContext context = Fixtures.context(10_000);

        strategy.compact(history, context);
        assertThat(context.state(Strategies.TOOL_OUTPUT_PRUNING)).hasSize(2);

        // the retention deleted the first turn
        List<ChatMessage> shorter = new ArrayList<>(history);
        shorter.subList(1, 5).clear();
        strategy.compact(shorter, context);

        assertThat(context.state(Strategies.TOOL_OUTPUT_PRUNING)).hasSize(1);
        assertThat(model.requests).hasSize(2);
    }

    @Test
    void asksNothingWithoutABudget() {
        Fixtures.RecordingDecisionModel model = new Fixtures.RecordingDecisionModel().yes("7c0de55", 0.9);

        List<ChatMessage> view = strategy(0, model).compact(history(), Fixtures.context(10_000));

        assertThat(model.requests).isEmpty();
        assertThat(toolResults(view).get(0).text())
                .isEqualTo("[Output of listDeployments pruned (" + DEPLOYMENTS.length() + " chars).]");
    }

    @Test
    void needsADecisionModel() {
        try {
            new ToolOutputPruningStrategy(new ToolOutputPruningStrategy.Options(2, 200, 120, false, true), archive);
            fail("expected a CompactionException");
        } catch (CompactionException e) {
            assertThat(e).hasMessageContaining("preview=excerpts needs a decision model");
        }
    }
}
