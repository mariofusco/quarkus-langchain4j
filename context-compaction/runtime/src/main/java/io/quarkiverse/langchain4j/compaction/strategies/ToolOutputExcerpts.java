package io.quarkiverse.langchain4j.compaction.strategies;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

import dev.langchain4j.model.decision.DecisionModel;
import dev.langchain4j.model.decision.request.ChoiceQuestion;
import dev.langchain4j.model.decision.request.DecisionRequest;
import dev.langchain4j.model.decision.response.ChoiceAnswer;
import dev.langchain4j.model.decision.response.DecisionResponse;

/**
 * Selects, with a decision model, the parts of a tool output that stay in its stub when it is pruned.
 * <p>
 * The output is cut into chunks, and the model chooses among them: which one gives the most important detail of
 * something the assistant's reply mentions, which the reply leaves out? The reply shows what mattered in the output, so
 * the details behind it are the ones a later turn is most likely to need. One of the options is "none of them". A chunk
 * is scored by how much the model prefers it to that option, and the chunks it prefers most are kept, up to a budget of
 * characters. The model only sees the chunks and a short description of the turn that produced the output, so the cost
 * of judging an output does not depend on the length of the conversation.
 * <p>
 * A choice makes the model compare the chunks. Asked about each chunk on its own, it finds a detail worth keeping in
 * most of them, and nothing tells which ones matter most.
 */
final class ToolOutputExcerpts {

    /**
     * Chunks with a lower score are never kept. The score of a chunk is its probability, divided by the sum of its
     * probability and the one of the option "none": 0.5 when the model prefers neither.
     */
    static final double THRESHOLD = 0.5;

    /**
     * Characters of one request: the description of the turn, the question and its options. It keeps most requests
     * within the context of the small decision models, about 2,000 tokens: text made of identifiers and numbers takes
     * more tokens per character, and can still exceed it. A request holds at least one chunk.
     */
    static final int MAX_REQUEST_CHARS = 4000;

    /**
     * Chunks offered in one request. With the option "none" it makes 26 options, the most the System One API of
     * TypeSafe accepts in a choice.
     */
    static final int MAX_REQUEST_CHUNKS = 25;

    /** Put between two kept chunks that do not follow each other in the output. */
    static final String SEPARATOR = " … ";

    static final String QUESTION = "Which excerpt of the tool output gives the most important detail of something the"
            + " assistant's reply mentions, which the reply itself leaves out?";

    /** The option chosen when no chunk is worth keeping. */
    static final String NONE = "none";
    static final String NONE_DESCRIPTION = "None of them: the excerpts are about things the assistant's reply does not"
            + " mention, are formatting or boilerplate, or only repeat what the reply states";

    private static final String QUESTION_NAME = "excerpt";

    /** The characters of a request besides the description of the turn and the chunks. */
    private static final int QUESTION_CHARS = QUESTION.length() + NONE.length() + NONE_DESCRIPTION.length();

    /** The characters an option adds to its chunk: its name. */
    private static final int OPTION_CHARS = optionName(99).length();

    /**
     * A tool output to judge.
     *
     * @param context what the model is told about the turn that produced the output
     */
    record Candidate(String context, String output) {
    }

    /**
     * @param excerpt the chunks kept, empty when none is worth keeping, {@code null} when the selection failed
     * @param failure why the selection failed, {@code null} when it did not
     * @param requests the number of requests sent to the decision model
     */
    record Selection(String excerpt, Throwable failure, int requests) {
    }

    /**
     * A request sent to the model, about the chunks from {@code from} (included) to {@code to} (excluded).
     */
    private record Batch(int from, int to, CompletableFuture<DecisionResponse> response) {
    }

    private ToolOutputExcerpts() {
    }

    /**
     * Selects the excerpts of the given outputs. All the requests are sent before the first answer is awaited, so
     * they run concurrently.
     *
     * @param budget the maximum number of characters of an output kept in its excerpt
     * @return one selection per candidate, in the same order
     */
    static List<Selection> select(DecisionModel model, List<Candidate> candidates, int budget) {
        int chunkChars = Math.max(1, budget / 2);
        List<List<String>> chunks = new ArrayList<>();
        List<List<Batch>> pending = new ArrayList<>();
        for (Candidate candidate : candidates) {
            // without a budget no chunk can be kept: nothing to ask
            List<String> parts = budget < 1 ? List.of() : chunk(candidate.output(), chunkChars);
            List<Batch> requests = new ArrayList<>();
            int from = 0;
            while (from < parts.size()) {
                int chars = candidate.context().length() + QUESTION_CHARS + OPTION_CHARS + parts.get(from).length();
                int to = from + 1;
                while (to < parts.size() && to - from < MAX_REQUEST_CHUNKS
                        && chars + OPTION_CHARS + parts.get(to).length() <= MAX_REQUEST_CHARS) {
                    chars += OPTION_CHARS + parts.get(to).length();
                    to++;
                }
                requests.add(new Batch(from, to, send(model, candidate.context(), parts, from, to)));
                from = to;
            }
            chunks.add(parts);
            pending.add(requests);
        }
        List<Selection> selections = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            selections.add(await(chunks.get(i), pending.get(i), budget));
        }
        return selections;
    }

    private static CompletableFuture<DecisionResponse> send(DecisionModel model, String context, List<String> chunks,
            int from, int to) {
        ChoiceQuestion.Builder question = ChoiceQuestion.builder().text(QUESTION);
        for (int i = from; i < to; i++) {
            question.option(optionName(i - from), chunks.get(i));
        }
        question.option(NONE, NONE_DESCRIPTION);
        try {
            return model.decideAsync(DecisionRequest.builder().input(context).question(QUESTION_NAME, question.build())
                    .build());
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private static Selection await(List<String> chunks, List<Batch> requests, int budget) {
        double[] scores = new double[chunks.size()];
        for (Batch batch : requests) {
            DecisionResponse response;
            try {
                response = batch.response().join();
            } catch (CompletionException | CancellationException e) {
                return new Selection(null, e.getCause() == null ? e : e.getCause(), requests.size());
            }
            if (response.isRefused(QUESTION_NAME)) {
                // a question the model refuses to answer keeps none of its chunks
                continue;
            }
            ChoiceAnswer answer = response.choice(QUESTION_NAME);
            if (answer.probabilities().isEmpty()) {
                return new Selection(null,
                        new IllegalStateException("the decision model did not report the probability of the options"),
                        requests.size());
            }
            double none = answer.probabilityOf(NONE);
            for (int i = batch.from(); i < batch.to(); i++) {
                double probability = answer.probabilityOf(optionName(i - batch.from()));
                // how much the model prefers the chunk to nothing: this compares chunks of different requests
                scores[i] = probability + none == 0 ? 0 : probability / (probability + none);
            }
        }
        return new Selection(pick(chunks, scores, budget), null, requests.size());
    }

    private static String optionName(int index) {
        return "excerpt_" + (index + 1);
    }

    /**
     * Keeps the chunks whose score reaches the {@link #THRESHOLD}, the best first, while they fit the budget, and
     * returns them in the order of the output.
     *
     * @return the excerpt, empty when no chunk is kept
     */
    static String pick(List<String> chunks, double[] scores, int budget) {
        List<Integer> ranked = new ArrayList<>();
        for (int i = 0; i < chunks.size(); i++) {
            if (scores[i] >= THRESHOLD) {
                ranked.add(i);
            }
        }
        ranked.sort(new Comparator<Integer>() {
            @Override
            public int compare(Integer a, Integer b) {
                int byScore = Double.compare(scores[b], scores[a]);
                return byScore != 0 ? byScore : Integer.compare(a, b);
            }
        });
        boolean[] kept = new boolean[chunks.size()];
        int used = 0;
        for (int index : ranked) {
            int length = chunks.get(index).length();
            if (used + length <= budget) {
                kept[index] = true;
                used += length;
            }
        }
        StringBuilder excerpt = new StringBuilder();
        for (int i = 0; i < kept.length; i++) {
            if (kept[i]) {
                if (!excerpt.isEmpty()) {
                    excerpt.append(kept[i - 1] ? " " : SEPARATOR);
                }
                excerpt.append(chunks.get(i));
            }
        }
        return excerpt.toString();
    }

    /**
     * Cuts a text into chunks of at most {@code maxChars} characters, whatever its format: lines are packed together
     * up to the limit, and a longer line is cut after its last comma, semicolon or space within the limit. Lines are
     * joined with a space, so a chunk has no line break.
     */
    static List<String> chunk(String text, int maxChars) {
        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String line : text.split("\n")) {
            String rest = line.strip();
            while (!rest.isEmpty()) {
                String piece = rest;
                if (rest.length() > maxChars) {
                    int cut = cut(rest, maxChars);
                    piece = rest.substring(0, cut).strip();
                    rest = rest.substring(cut).strip();
                } else {
                    rest = "";
                }
                if (!current.isEmpty() && current.length() + 1 + piece.length() > maxChars) {
                    chunks.add(current.toString());
                    current.setLength(0);
                }
                if (!current.isEmpty()) {
                    current.append(' ');
                }
                current.append(piece);
            }
        }
        if (!current.isEmpty()) {
            chunks.add(current.toString());
        }
        return chunks;
    }

    /**
     * @return where to cut a line longer than {@code maxChars}: after its last comma, semicolon or space within the
     *         limit, or at the limit when it has none
     */
    private static int cut(String line, int maxChars) {
        for (int i = maxChars - 1; i > 0; i--) {
            char c = line.charAt(i);
            if (c == ',' || c == ';' || c == ' ') {
                return i + 1;
            }
        }
        return maxChars;
    }
}
