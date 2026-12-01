package io.quarkiverse.langchain4j.compaction.deployment;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.function.Consumer;
import java.util.function.Supplier;

import org.jboss.shrinkwrap.api.ShrinkWrap;
import org.jboss.shrinkwrap.api.spec.JavaArchive;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.UserMessage;
import io.quarkiverse.langchain4j.RegisterAiService;
import io.quarkus.test.QuarkusExtensionTest;

/**
 * {@code tool-output-pruning.preview=excerpts} in an application without a decision model fails the application
 * start, and the message says how to provide one.
 */
class MissingDecisionModelTest {

    @RegisterExtension
    static final QuarkusExtensionTest test = new QuarkusExtensionTest()
            .setArchiveProducer(new Supplier<JavaArchive>() {
                @Override
                public JavaArchive get() {
                    return ShrinkWrap.create(JavaArchive.class).addClasses(Assistant.class,
                            CompactionProfilesTest.FakeModel.class, CompactionProfilesTest.FakeModelSupplier.class);
                }
            })
            // the default pipeline starts with tool-output-pruning
            .overrideConfigKey("quarkus.langchain4j.compaction.tool-output-pruning.preview", "excerpts")
            .assertException(new Consumer<Throwable>() {
                @Override
                public void accept(Throwable e) {
                    assertThat(e)
                            .hasStackTraceContaining("tool-output-pruning.preview=excerpts needs a decision model,"
                                    + " but no default decision model is available")
                            .hasStackTraceContaining("quarkus.langchain4j.compaction.tool-output-pruning.decision-model-name")
                            .hasStackTraceContaining("quarkus.langchain4j.decision-model.provider")
                            .hasStackTraceContaining("in compaction profile default");
                }
            });

    @RegisterAiService(chatLanguageModelSupplier = CompactionProfilesTest.FakeModelSupplier.class)
    interface Assistant {
        String chat(@MemoryId String id, @UserMessage String question);
    }

    @Test
    void failsTheStart() {
        // the assertion is in assertException
    }
}
