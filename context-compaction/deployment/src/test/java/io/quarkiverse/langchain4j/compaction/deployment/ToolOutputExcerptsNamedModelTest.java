package io.quarkiverse.langchain4j.compaction.deployment;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import jakarta.enterprise.context.control.ActivateRequestContext;
import jakarta.inject.Inject;
import jakarta.inject.Singleton;

import org.jboss.shrinkwrap.api.ShrinkWrap;
import org.jboss.shrinkwrap.api.spec.JavaArchive;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import dev.langchain4j.model.decision.DecisionModel;
import dev.langchain4j.model.decision.request.ChoiceQuestion;
import dev.langchain4j.model.decision.request.DecisionRequest;
import dev.langchain4j.model.decision.request.Question;
import dev.langchain4j.model.decision.response.ChoiceAnswer;
import dev.langchain4j.model.decision.response.DecisionResponse;
import io.quarkiverse.langchain4j.ModelName;
import io.quarkus.test.QuarkusExtensionTest;

/**
 * {@code tool-output-pruning.decision-model-name} selects the decision model that judges the excerpts. The application
 * has no default decision model: the start would fail if the name was ignored.
 */
class ToolOutputExcerptsNamedModelTest {

    @RegisterExtension
    static final QuarkusExtensionTest test = new QuarkusExtensionTest()
            .setArchiveProducer(new Supplier<JavaArchive>() {
                @Override
                public JavaArchive get() {
                    return ShrinkWrap.create(JavaArchive.class).addClasses(ToolOutputExcerptsTest.Agent.class,
                            ToolOutputExcerptsTest.Orders.class, ToolOutputExcerptsTest.FakeModel.class,
                            ToolOutputExcerptsTest.FakeModelSupplier.class, Picker.class);
                }
            })
            .overrideConfigKey("quarkus.langchain4j.compaction.strategy", "tool-output-pruning")
            .overrideConfigKey("quarkus.langchain4j.compaction.tool-output-pruning.keep-last-turns", "1")
            .overrideConfigKey("quarkus.langchain4j.compaction.tool-output-pruning.preview", "excerpts")
            .overrideConfigKey("quarkus.langchain4j.compaction.tool-output-pruning.decision-model-name", "picker")
            .overrideConfigKey("quarkus.langchain4j.compaction.budget.context-window", "2000")
            .overrideConfigKey("quarkus.langchain4j.compaction.budget.reserved-completion-tokens", "0");

    /**
     * Chooses the chunk with the tracking number, and "none" when no chunk has it.
     */
    @Singleton
    @ModelName("picker")
    public static class Picker implements DecisionModel {

        @Override
        public DecisionResponse doDecide(DecisionRequest request) {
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
    }

    @Inject
    ToolOutputExcerptsTest.Agent agent;

    @Inject
    ToolOutputExcerptsTest.FakeModel model;

    @Test
    @ActivateRequestContext
    void theNamedModelSelectsTheExcerpts() {
        agent.chat("orders", "Look up order 1");
        agent.chat("orders", "Look up order 2");

        List<String> outputs = model.lastToolOutputs();
        assertThat(outputs).hasSize(2);
        assertThat(outputs.get(0)).contains("Excerpts: ").contains("tracking number TRK-1-9K3PD;");
    }
}
