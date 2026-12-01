package io.quarkiverse.langchain4j.compaction.strategies;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import jakarta.enterprise.inject.Any;
import jakarta.enterprise.inject.Default;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import org.jboss.logging.Logger;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.decision.DecisionModel;
import io.quarkiverse.langchain4j.ModelName;
import io.quarkiverse.langchain4j.compaction.ArchivedToolOutputs;
import io.quarkiverse.langchain4j.compaction.CompactionContext;
import io.quarkiverse.langchain4j.compaction.CompactionException;
import io.quarkiverse.langchain4j.compaction.CompactionMessages;
import io.quarkiverse.langchain4j.compaction.CompactionStrategy;
import io.quarkiverse.langchain4j.compaction.Conversation;
import io.quarkiverse.langchain4j.compaction.ToolOutputArchive;
import io.quarkiverse.langchain4j.compaction.runtime.CompactionConfig;
import io.quarkiverse.langchain4j.compaction.runtime.CompactionModelsConfig;
import io.smallrye.common.annotation.Experimental;
import io.smallrye.common.annotation.Identifier;

/**
 * Replaces large tool outputs of older turns with a short stub. The full output is stored in the
 * {@link ToolOutputArchive}, so the application can show it, and the model can read it again with
 * {@link ArchivedToolOutputs} when {@code tool-output-pruning.retrieval=tool}.
 * <p>
 * This is usually the cheapest and most effective first step: tool outputs (search results, database rows, API
 * payloads) dominate the context of agentic conversations, and the model rarely needs them verbatim after it has
 * used them.
 * <p>
 * The stub previews the output: its first characters by default, or, with {@code tool-output-pruning.preview=excerpts},
 * the parts a decision model judges worth keeping (see {@link ToolOutputExcerpts}). An output is judged once, the first
 * time it is pruned, and its excerpt is kept in the state of the conversation. The model judges an output against the
 * assistant's reply of its turn: the output of a turn without a reply previews its first characters.
 */
@Singleton
@Identifier(Strategies.TOOL_OUTPUT_PRUNING)
@Experimental("This feature is experimental and the API is subject to change")
public class ToolOutputPruningStrategy implements CompactionStrategy {

    private static final Logger LOG = Logger.getLogger(ToolOutputPruningStrategy.class);

    // What the decision model is told about a turn is cut part by part, so that the whole leaves room for questions in
    // a request (see ToolOutputExcerpts.MAX_REQUEST_CHARS)
    private static final int MAX_GOAL_CHARS = 500;
    private static final int MAX_REQUEST_CHARS = 500;
    private static final int MAX_ARGUMENTS_CHARS = 200;
    private static final int MAX_REPLY_CHARS = 800;

    /**
     * @param retrievalTool whether stubs tell the model to call {@link ArchivedToolOutputs#TOOL_NAME}
     * @param excerpts whether the preview of a stub is made of the excerpts selected by a decision model
     */
    public record Options(int keepLastTurns, int minChars, int previewChars, boolean retrievalTool, boolean excerpts) {

        public Options(int keepLastTurns, int minChars, int previewChars) {
            this(keepLastTurns, minChars, previewChars, false);
        }

        public Options(int keepLastTurns, int minChars, int previewChars, boolean retrievalTool) {
            this(keepLastTurns, minChars, previewChars, retrievalTool, false);
        }
    }

    private final Options options;
    private final ToolOutputArchive archive;
    private final DecisionModel decisionModel;

    @Inject
    public ToolOutputPruningStrategy(CompactionConfig config, CompactionModelsConfig models, ToolOutputArchive archive,
            @Any Instance<DecisionModel> decisionModels) {
        this(config.defaultProfile(), archive, select(config.defaultProfile(), models, decisionModels));
    }

    public ToolOutputPruningStrategy(CompactionConfig.Profile profile, ToolOutputArchive archive) {
        this(profile, archive, null);
    }

    /**
     * @param decisionModel the model selecting the excerpts, {@code null} when the profile previews the prefix
     */
    public ToolOutputPruningStrategy(CompactionConfig.Profile profile, ToolOutputArchive archive,
            DecisionModel decisionModel) {
        this(new Options(profile.toolOutputPruning().keepLastTurns(), profile.toolOutputPruning().minChars(),
                profile.toolOutputPruning().previewChars(),
                profile.toolOutputPruning().retrieval() == CompactionConfig.Profile.ToolOutputPruning.Retrieval.TOOL,
                profile.toolOutputPruning().preview() == CompactionConfig.Profile.ToolOutputPruning.Preview.EXCERPTS),
                archive, decisionModel);
    }

    public ToolOutputPruningStrategy(Options options, ToolOutputArchive archive) {
        this(options, archive, null);
    }

    /**
     * @param decisionModel the model selecting the excerpts, {@code null} when the options do not ask for excerpts
     * @throws CompactionException if the options ask for excerpts and there is no decision model
     */
    public ToolOutputPruningStrategy(Options options, ToolOutputArchive archive, DecisionModel decisionModel) {
        if (options.excerpts() && decisionModel == null) {
            throw new CompactionException("tool-output-pruning.preview=excerpts needs a decision model");
        }
        this.options = options;
        this.archive = archive;
        this.decisionModel = decisionModel;
    }

    /**
     * @return the decision model selecting the excerpts of the profile, {@code null} if the profile previews the prefix
     * @throws CompactionException if the profile asks for excerpts and the decision model is not available
     */
    public static DecisionModel select(CompactionConfig.Profile profile, CompactionModelsConfig config,
            Instance<DecisionModel> models) {
        if (profile.toolOutputPruning().preview() != CompactionConfig.Profile.ToolOutputPruning.Preview.EXCERPTS) {
            return null;
        }
        Optional<String> name = config.toolOutputPruning().decisionModelName();
        Instance<DecisionModel> candidate = name.isPresent()
                ? models.select(ModelName.Literal.of(name.get()))
                : models.select(Default.Literal.INSTANCE);
        if (!candidate.isResolvable()) {
            throw new CompactionException("tool-output-pruning.preview=excerpts needs a decision model, but "
                    + (name.isPresent() ? "the decision model '" + name.get() + "' is not available"
                            : "no default decision model is available")
                    + ". Add an extension providing decision models, such as quarkus-langchain4j-openai, and either"
                    + " name a model with quarkus.langchain4j.compaction.tool-output-pruning.decision-model-name or"
                    + " make the default one available with quarkus.langchain4j.decision-model.provider");
        }
        return candidate.get();
    }

    @Override
    public List<ChatMessage> compact(Conversation conversation, CompactionContext context) {
        List<Conversation.Turn> turns = conversation.turns();
        int protectedFrom = Math.max(0, turns.size() - options.keepLastTurns());
        Map<ToolExecutionResultMessage, String> excerpts = options.excerpts()
                ? excerpts(conversation, turns, protectedFrom, context)
                : null;
        List<Conversation.Segment> result = new ArrayList<>();
        int pruned = 0;
        long savedChars = 0;
        for (Conversation.Turn turn : turns) {
            for (Conversation.Segment segment : turn.segments()) {
                if (turn.index() >= protectedFrom || segment.kind() != Conversation.Kind.TOOL_EXCHANGE) {
                    result.add(segment);
                    continue;
                }
                List<ChatMessage> rewritten = new ArrayList<>();
                for (ChatMessage message : segment.messages()) {
                    if (message instanceof ToolExecutionResultMessage toolResult && prunable(toolResult)) {
                        ToolExecutionResultMessage stub = prune(toolResult,
                                excerpts == null ? null : excerpts.get(toolResult), context);
                        if (excerpts != null && stub.text().length() >= toolResult.text().length()) {
                            // the excerpts take as much room as the output: keep the output
                            rewritten.add(message);
                            continue;
                        }
                        rewritten.add(stub);
                        pruned++;
                        savedChars += toolResult.text().length();
                    } else {
                        rewritten.add(message);
                    }
                }
                result.add(new Conversation.Segment(segment.kind(), rewritten));
            }
        }
        if (pruned > 0) {
            context.note(Strategies.TOOL_OUTPUT_PRUNING,
                    "pruned " + pruned + " tool outputs (" + savedChars + " chars archived)");
        }
        return conversation.assemble(result);
    }

    private boolean prunable(ToolExecutionResultMessage toolResult) {
        return !CompactionMessages.isDerived(toolResult)
                && toolResult.text() != null
                && toolResult.text().length() >= options.minChars();
    }

    /**
     * @return the excerpt of each output to prune; an output whose excerpt could not be selected, or whose turn has
     *         no assistant reply to judge it against, has no entry, and its stub previews the prefix
     */
    private Map<ToolExecutionResultMessage, String> excerpts(Conversation conversation, List<Conversation.Turn> turns,
            int protectedFrom, CompactionContext context) {
        Map<String, Object> cache = context.state(Strategies.TOOL_OUTPUT_PRUNING);
        String goal = goal(conversation);
        List<ToolExecutionResultMessage> outputs = new ArrayList<>();
        List<String> keys = new ArrayList<>();
        // outputs that are not judged yet; identical outputs of the same tool call id are judged once
        Map<String, ToolOutputExcerpts.Candidate> candidates = new LinkedHashMap<>();
        boolean prunedBefore = false;
        for (Conversation.Turn turn : turns) {
            for (Conversation.Segment segment : turn.segments()) {
                for (ChatMessage message : segment.messages()) {
                    if (!(message instanceof ToolExecutionResultMessage toolResult)) {
                        continue;
                    }
                    if (CompactionMessages.isDerived(toolResult)) {
                        prunedBefore = true;
                    } else if (turn.index() < protectedFrom && segment.kind() == Conversation.Kind.TOOL_EXCHANGE
                            && prunable(toolResult)) {
                        String key = toolResult.id() + "#" + toolResult.text().hashCode();
                        outputs.add(toolResult);
                        keys.add(key);
                        if (!cache.containsKey(key) && !candidates.containsKey(key)) {
                            String description = describe(goal, turn, segment, toolResult);
                            if (description != null) {
                                candidates.put(key, new ToolOutputExcerpts.Candidate(description, toolResult.text()));
                            }
                        }
                    }
                }
            }
        }
        if (!candidates.isEmpty()) {
            judge(candidates, cache, context);
        }
        if (!prunedBefore) {
            // the conversation is the original history: forget the outputs that left it, so the cache does not outgrow it
            cache.keySet().retainAll(new HashSet<>(keys));
        }
        Map<ToolExecutionResultMessage, String> excerpts = new IdentityHashMap<>();
        for (int i = 0; i < outputs.size(); i++) {
            Object excerpt = cache.get(keys.get(i));
            if (excerpt != null) {
                excerpts.put(outputs.get(i), (String) excerpt);
            }
        }
        return excerpts;
    }

    /**
     * Selects the excerpts of the candidates and caches them. A failed selection is not cached: the output previews
     * the prefix this time, and is judged again by the next compaction.
     */
    private void judge(Map<String, ToolOutputExcerpts.Candidate> candidates, Map<String, Object> cache,
            CompactionContext context) {
        List<String> keys = new ArrayList<>(candidates.keySet());
        List<ToolOutputExcerpts.Selection> selections = ToolOutputExcerpts.select(decisionModel,
                new ArrayList<>(candidates.values()), options.previewChars());
        int judged = 0;
        int requests = 0;
        int failed = 0;
        Throwable failure = null;
        for (int i = 0; i < selections.size(); i++) {
            ToolOutputExcerpts.Selection selection = selections.get(i);
            requests += selection.requests();
            if (selection.excerpt() == null) {
                failed++;
                failure = failure == null ? selection.failure() : failure;
            } else {
                cache.put(keys.get(i), selection.excerpt());
                judged++;
            }
        }
        if (judged > 0) {
            context.note(Strategies.TOOL_OUTPUT_PRUNING, "selected the excerpts of " + judged + " tool outputs ("
                    + requests + " decision requests)");
        }
        if (failed > 0) {
            LOG.warnf(failure, "Excerpt selection failed for %d tool outputs of conversation %s, using the prefix", failed,
                    context.memoryId());
            context.note(Strategies.TOOL_OUTPUT_PRUNING, "excerpt selection failed for " + failed + " tool outputs ("
                    + failure.getMessage() + "), used the prefix");
        }
    }

    /**
     * @return the first user message of the conversation, which usually states its goal, or {@code null}
     */
    private static String goal(Conversation conversation) {
        for (Conversation.Segment segment : conversation.segments()) {
            if (segment.kind() == Conversation.Kind.USER) {
                return CompactionMessages.text(segment.first());
            }
        }
        return null;
    }

    /**
     * What the decision model is told about an output: the goal of the conversation, and the request, the tool call
     * and the assistant's reply of the turn that produced it.
     *
     * @return {@code null} when the turn has no assistant reply
     */
    private static String describe(String goal, Conversation.Turn turn, Conversation.Segment exchange,
            ToolExecutionResultMessage output) {
        String request = turn.first() instanceof UserMessage && !CompactionMessages.isDerived(turn.first())
                ? CompactionMessages.text(turn.first())
                : null;
        StringBuilder reply = new StringBuilder();
        for (ChatMessage message : turn.messages()) {
            if (message instanceof AiMessage ai && ai.text() != null && !ai.text().isBlank()) {
                reply.append(reply.isEmpty() ? "" : " ").append(ai.text());
            }
        }
        if (reply.isEmpty()) {
            return null;
        }
        StringBuilder description = new StringBuilder();
        if (goal != null && !goal.equals(request)) {
            description.append("Goal of the conversation: ").append(cap(goal, MAX_GOAL_CHARS)).append('\n');
        }
        if (request != null) {
            description.append("User request: ").append(cap(request, MAX_REQUEST_CHARS)).append('\n');
        }
        description.append("Tool call: ").append(output.toolName()).append(' ')
                .append(cap(arguments(exchange, output), MAX_ARGUMENTS_CHARS)).append('\n');
        description.append("Assistant reply: ").append(cap(reply.toString(), MAX_REPLY_CHARS));
        return description.toString();
    }

    private static String arguments(Conversation.Segment exchange, ToolExecutionResultMessage output) {
        if (exchange.first() instanceof AiMessage ai && ai.hasToolExecutionRequests()) {
            for (ToolExecutionRequest request : ai.toolExecutionRequests()) {
                if (Objects.equals(request.id(), output.id()) && Objects.equals(request.name(), output.toolName())
                        && request.arguments() != null) {
                    return request.arguments();
                }
            }
        }
        return "";
    }

    private static String cap(String text, int maxChars) {
        return text.length() <= maxChars ? text : text.substring(0, maxChars);
    }

    /**
     * @param excerpt the excerpt selected by the decision model, possibly empty; {@code null} to preview the prefix
     */
    private ToolExecutionResultMessage prune(ToolExecutionResultMessage result, String excerpt,
            CompactionContext context) {
        String text = result.text();
        String reference = archive == null ? null : archive.put(context.memoryId(), result.id(), text);
        StringBuilder stub = new StringBuilder("[Output of ").append(result.toolName()).append(" pruned (")
                .append(text.length()).append(" chars).");
        if (excerpt == null) {
            String preview = text.substring(0, Math.min(options.previewChars(), text.length())).replace('\n', ' ');
            stub.append(" Preview: ").append(preview).append("...");
        } else if (!excerpt.isEmpty()) {
            stub.append(" Excerpts: ").append(excerpt);
        }
        if (options.retrievalTool() && reference != null) {
            stub.append(" Read it with ").append(ArchivedToolOutputs.TOOL_NAME).append(" reference=\"")
                    .append(reference).append('"');
        }
        stub.append(']');
        return CompactionMessages.replaceToolResult(result, stub.toString(), CompactionMessages.KIND_PRUNED);
    }

    @Override
    public String description() {
        return "Replaces tool outputs older than " + options.keepLastTurns() + " turns with an archived stub"
                + (options.excerpts() ? " previewing the excerpts selected by a decision model" : "");
    }
}
