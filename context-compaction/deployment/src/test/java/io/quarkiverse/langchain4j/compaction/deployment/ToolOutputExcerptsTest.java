package io.quarkiverse.langchain4j.compaction.deployment;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.control.ActivateRequestContext;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import org.jboss.shrinkwrap.api.ShrinkWrap;
import org.jboss.shrinkwrap.api.spec.JavaArchive;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.decision.DecisionModel;
import dev.langchain4j.model.decision.request.ChoiceQuestion;
import dev.langchain4j.model.decision.request.DecisionRequest;
import dev.langchain4j.model.decision.request.Question;
import dev.langchain4j.model.decision.request.TextInput;
import dev.langchain4j.model.decision.response.ChoiceAnswer;
import dev.langchain4j.model.decision.response.DecisionResponse;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;
import io.quarkiverse.langchain4j.RegisterAiService;
import io.quarkiverse.langchain4j.compaction.CompactionMessages;
import io.quarkus.test.QuarkusExtensionTest;

/**
 * With {@code tool-output-pruning.preview=excerpts}, the stub of a pruned output holds the parts of the output the
 * decision model judged worth keeping, and each output is judged once.
 */
class ToolOutputExcerptsTest {

    @RegisterExtension
    static final QuarkusExtensionTest test = new QuarkusExtensionTest()
            .setArchiveProducer(new Supplier<JavaArchive>() {
                @Override
                public JavaArchive get() {
                    return ShrinkWrap.create(JavaArchive.class).addClasses(Agent.class, Orders.class, FakeModel.class,
                            FakeModelSupplier.class, FakeDecisionModel.class);
                }
            })
            .overrideConfigKey("quarkus.langchain4j.compaction.strategy", "tool-output-pruning")
            .overrideConfigKey("quarkus.langchain4j.compaction.tool-output-pruning.keep-last-turns", "1")
            .overrideConfigKey("quarkus.langchain4j.compaction.tool-output-pruning.preview", "excerpts")
            // two outputs exceed the trigger: every turn after the first one compacts
            .overrideConfigKey("quarkus.langchain4j.compaction.budget.context-window", "2000")
            .overrideConfigKey("quarkus.langchain4j.compaction.budget.reserved-completion-tokens", "0");

    @RegisterAiService(chatLanguageModelSupplier = FakeModelSupplier.class, tools = Orders.class)
    interface Agent {
        @SystemMessage("You answer questions about orders.")
        String chat(@MemoryId String id, @UserMessage String question);
    }

    @ApplicationScoped
    public static class Orders {
        @Tool("Looks up an order")
        public String lookupOrder(String id) {
            return output(id);
        }

        /**
         * About 3600 characters on one line, with the tracking number in the middle.
         */
        static String output(String id) {
            String line = "order " + id + " line; ";
            return line.repeat(128) + "tracking number TRK-" + id + "-9K3PD; " + line.repeat(128);
        }
    }

    /**
     * Calls lookupOrder for "Look up order N", and answers once it has the output.
     */
    @Singleton
    public static class FakeModel implements ChatModel {
        final List<List<ChatMessage>> requests = new CopyOnWriteArrayList<>();

        @Override
        public ChatResponse doChat(ChatRequest request) {
            requests.add(request.messages());
            ChatMessage last = request.messages().get(request.messages().size() - 1);
            if (last instanceof ToolExecutionResultMessage) {
                return ChatResponse.builder().aiMessage(AiMessage.from("Done.")).build();
            }
            String id = CompactionMessages.text(last).substring("Look up order ".length());
            return ChatResponse.builder().aiMessage(AiMessage.from(ToolExecutionRequest.builder()
                    .id("call_" + id).name("lookupOrder").arguments("{\"id\":\"" + id + "\"}").build())).build();
        }

        /**
         * @return the tool outputs of the last request the model received
         */
        List<String> lastToolOutputs() {
            List<String> outputs = new ArrayList<>();
            for (ChatMessage message : requests.get(requests.size() - 1)) {
                if (message instanceof ToolExecutionResultMessage result) {
                    outputs.add(result.text());
                }
            }
            return outputs;
        }
    }

    public static class FakeModelSupplier implements Supplier<ChatModel> {
        @Override
        public ChatModel get() {
            return io.quarkus.arc.Arc.container().instance(FakeModel.class).get();
        }
    }

    /**
     * Chooses the chunk with the tracking number, and "none" when no chunk has it.
     */
    @Singleton
    public static class FakeDecisionModel implements DecisionModel {
        final List<DecisionRequest> requests = new CopyOnWriteArrayList<>();

        @Override
        public DecisionResponse doDecide(DecisionRequest request) {
            requests.add(request);
            DecisionResponse.Builder response = DecisionResponse.builder();
            for (Map.Entry<String, Question> question : request.questions().entrySet()) {
                String chosen = "none";
                for (Map.Entry<String, String> option : ((ChoiceQuestion) question.getValue()).options().entrySet()) {
                    if (option.getValue().contains("TRK-")) {
                        chosen = option.getKey();
                    }
                }
                response.answer(question.getKey(), ChoiceAnswer.builder().value(chosen).probability(chosen, 0.9).build());
            }
            return response.build();
        }

        @Override
        public CompletableFuture<DecisionResponse> doDecideAsync(DecisionRequest request) {
            return CompletableFuture.completedFuture(doDecide(request));
        }

        /**
         * @return the number of requests about the output of the given order
         */
        int requestsAbout(String order) {
            int count = 0;
            for (DecisionRequest request : requests) {
                if (((TextInput) request.input()).text().contains("User request: Look up order " + order + "\n")) {
                    count++;
                }
            }
            return count;
        }
    }

    @Inject
    Agent agent;

    @Inject
    FakeModel model;

    @Inject
    FakeDecisionModel decisionModel;

    @Test
    @ActivateRequestContext
    void theModelReceivesTheExcerptsOfOldOutputs() {
        agent.chat("orders", "Look up order 1");
        agent.chat("orders", "Look up order 2");
        agent.chat("orders", "Look up order 3");

        List<String> outputs = model.lastToolOutputs();
        assertThat(outputs).hasSize(3);
        assertThat(outputs.get(0))
                .startsWith("[Output of lookupOrder pruned (" + Orders.output("1").length() + " chars). Excerpts: ")
                .contains("tracking number TRK-1-9K3PD;").endsWith("]").hasSizeLessThan(200);
        assertThat(outputs.get(1)).contains("Excerpts: ").contains("tracking number TRK-2-9K3PD;").hasSizeLessThan(200);
        // the output of the last turn is not pruned
        assertThat(outputs.get(2)).isEqualTo(Orders.output("3"));

        // the decision model was told about the turn of each output, and asked to choose among its chunks
        DecisionRequest first = decisionModel.requests.get(0);
        assertThat(((TextInput) first.input()).text()).isEqualTo("""
                User request: Look up order 1
                Tool call: lookupOrder {"id":"1"}
                Assistant reply: Done.""");
        assertThat(first.questions()).hasSize(1);
        ChoiceQuestion question = (ChoiceQuestion) first.questions().values().iterator().next();
        assertThat(question.options()).hasSizeGreaterThan(2).containsKey("none");
        // the first option is the first chunk of the output
        assertThat(question.options().values().iterator().next()).startsWith("order 1 line; order 1 line;");
        int judgingTheFirstOutput = decisionModel.requestsAbout("1");
        assertThat(judgingTheFirstOutput).isGreaterThan(1);
        assertThat(decisionModel.requestsAbout("2")).isEqualTo(judgingTheFirstOutput);
        assertThat(decisionModel.requestsAbout("3")).isZero();

        // the next turn compacts again: the third output is judged, the first two are not judged again
        agent.chat("orders", "Look up order 4");

        assertThat(model.lastToolOutputs().get(2)).contains("Excerpts: ").contains("tracking number TRK-3-9K3PD;");
        assertThat(decisionModel.requestsAbout("3")).isEqualTo(judgingTheFirstOutput);
        assertThat(decisionModel.requestsAbout("1")).isEqualTo(judgingTheFirstOutput);
        assertThat(decisionModel.requestsAbout("2")).isEqualTo(judgingTheFirstOutput);
    }
}
