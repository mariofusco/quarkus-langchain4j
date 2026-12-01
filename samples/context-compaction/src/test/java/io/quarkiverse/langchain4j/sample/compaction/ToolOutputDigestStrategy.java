package io.quarkiverse.langchain4j.sample.compaction;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import io.quarkiverse.langchain4j.ModelName;
import io.quarkiverse.langchain4j.compaction.CompactionContext;
import io.quarkiverse.langchain4j.compaction.CompactionMessages;
import io.quarkiverse.langchain4j.compaction.CompactionStrategy;
import io.quarkiverse.langchain4j.compaction.Conversation;
import io.smallrye.common.annotation.Identifier;

/**
 * The competitor of {@code tool-output-pruning.preview=excerpts} in {@link StrategyEvaluationTest}: it prunes the same
 * tool outputs with the same budget of characters, but the stub holds a digest written by the summarizer model instead
 * of excerpts selected by a decision model.
 * <p>
 * Like the excerpts, a digest is written once per output, from the output and its own turn only, and cached in the
 * state of the conversation. The model is called for one output after the other, so the time this strategy spends
 * compacting is an upper bound.
 */
@ApplicationScoped
@Identifier(ToolOutputDigestStrategy.ID)
public class ToolOutputDigestStrategy implements CompactionStrategy {

    static final String ID = "tool-output-digest";

    private static final int KEEP_LAST_TURNS = 2;
    private static final int MIN_CHARS = 200;
    private static final int DIGEST_CHARS = 300;

    private static final String INSTRUCTIONS = """
            You shorten the output of a tool called by an AI assistant: the assistant will drop the output and keep \
            your digest.
            List the facts of the output that the conversation may need later: identifiers, names, numbers, dates, \
            statuses and constraints. Keep every identifier verbatim. Skip what the assistant's reply already states. \
            Do not invent anything.
            Write one line of at most %d characters, the facts separated by semicolons, without any introduction.""";

    @Inject
    @ModelName("summarizer")
    ChatModel model;

    @Override
    public List<ChatMessage> compact(Conversation conversation, CompactionContext context) {
        List<Conversation.Turn> turns = conversation.turns();
        int protectedFrom = Math.max(0, turns.size() - KEEP_LAST_TURNS);
        Map<String, Object> cache = context.state(ID);
        String goal = goal(conversation);
        List<Conversation.Segment> result = new ArrayList<>();
        int pruned = 0;
        int written = 0;
        for (Conversation.Turn turn : turns) {
            for (Conversation.Segment segment : turn.segments()) {
                if (turn.index() >= protectedFrom || segment.kind() != Conversation.Kind.TOOL_EXCHANGE) {
                    result.add(segment);
                    continue;
                }
                List<ChatMessage> rewritten = new ArrayList<>();
                for (ChatMessage message : segment.messages()) {
                    if (!(message instanceof ToolExecutionResultMessage output) || CompactionMessages.isDerived(output)
                            || output.text() == null || output.text().length() < MIN_CHARS) {
                        rewritten.add(message);
                        continue;
                    }
                    String key = output.id() + "#" + output.text().hashCode();
                    String digest = (String) cache.get(key);
                    if (digest == null) {
                        digest = digest(goal, turn, output);
                        cache.put(key, digest);
                        written++;
                    }
                    String stub = "[Output of " + output.toolName() + " pruned (" + output.text().length()
                            + " chars). Digest: " + digest + "]";
                    if (stub.length() >= output.text().length()) {
                        rewritten.add(message);
                        continue;
                    }
                    rewritten.add(CompactionMessages.replaceToolResult(output, stub, CompactionMessages.KIND_PRUNED));
                    pruned++;
                }
                result.add(new Conversation.Segment(segment.kind(), rewritten));
            }
        }
        if (pruned > 0) {
            context.note(ID, "pruned " + pruned + " tool outputs, wrote " + written + " digests");
        }
        return conversation.assemble(result);
    }

    private String digest(String goal, Conversation.Turn turn, ToolExecutionResultMessage output) {
        String text = model.chat(SystemMessage.from(INSTRUCTIONS.formatted(DIGEST_CHARS)),
                UserMessage.from(describe(goal, turn, output) + "\n\nTool output:\n" + output.text())).aiMessage().text();
        String digest = text == null ? "" : text.strip().replace('\n', ' ');
        return digest.length() <= DIGEST_CHARS ? digest : digest.substring(0, DIGEST_CHARS);
    }

    private static String goal(Conversation conversation) {
        for (Conversation.Segment segment : conversation.segments()) {
            if (segment.kind() == Conversation.Kind.USER) {
                return CompactionMessages.text(segment.first());
            }
        }
        return null;
    }

    /**
     * What the decision model is told about the turn for the excerpts, without its cuts: the goal of the conversation,
     * and the request, the tool call and the assistant's reply of the turn.
     */
    private static String describe(String goal, Conversation.Turn turn, ToolExecutionResultMessage output) {
        String request = turn.first() instanceof UserMessage && !CompactionMessages.isDerived(turn.first())
                ? CompactionMessages.text(turn.first())
                : null;
        String arguments = "";
        StringBuilder reply = new StringBuilder();
        for (ChatMessage message : turn.messages()) {
            if (!(message instanceof AiMessage ai)) {
                continue;
            }
            if (ai.hasToolExecutionRequests()) {
                for (ToolExecutionRequest call : ai.toolExecutionRequests()) {
                    if (Objects.equals(call.id(), output.id()) && call.arguments() != null) {
                        arguments = call.arguments();
                    }
                }
            }
            if (ai.text() != null && !ai.text().isBlank()) {
                reply.append(reply.isEmpty() ? "" : " ").append(ai.text());
            }
        }
        StringBuilder description = new StringBuilder();
        if (goal != null && !goal.equals(request)) {
            description.append("Goal of the conversation: ").append(goal).append('\n');
        }
        if (request != null) {
            description.append("User request: ").append(request).append('\n');
        }
        description.append("Tool call: ").append(output.toolName()).append(' ').append(arguments);
        if (!reply.isEmpty()) {
            description.append('\n').append("Assistant reply: ").append(reply);
        }
        return description.toString();
    }
}
