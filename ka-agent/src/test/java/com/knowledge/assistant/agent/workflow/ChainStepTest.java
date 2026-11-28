package com.knowledge.assistant.agent.workflow;

import com.knowledge.assistant.common.exception.AiServiceException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.*;

class ChainStepTest {

    @Test
    @DisplayName("Chain step should pass output of each step to the next")
    void shouldPassOutputOfEachStepToTheNext() {
        ChainStep chain = new ChainStep("knowledge-chain", List.of(
                new StubStep("first", s -> "context: " + s),
                new StubStep("second", s -> s + " -> answer")));

        assertEquals("context: test -> answer", chain.execute("test"));
    }

    @Test
    @DisplayName("Chain step should stop the chain when an intermediate step returns null")
    void shouldStopChainWhenIntermediateStepReturnsNull() {
        // Given — ChatClientStep.content() can return null on an empty model response
        List<String> inputsSeenByLastStep = new ArrayList<>();
        ChainStep chain = new ChainStep("knowledge-chain", List.of(
                new StubStep("first", s -> "ok"),
                new StubStep("null-step", s -> null),
                new StubStep("last", s -> {
                    inputsSeenByLastStep.add(s);
                    return s + "!";
                })));

        // When — the old behaviour fed null into the next step and returned null
        AiServiceException thrown = assertThrows(AiServiceException.class, () -> chain.execute("test"));

        // Then
        assertTrue(thrown.getMessage().contains("null-step"), "should name the failing step: " + thrown.getMessage());
        assertTrue(inputsSeenByLastStep.isEmpty(), "downstream steps must not run on null content");
    }

    @Test
    @DisplayName("Chain step should fail when the last step returns null instead of returning null")
    void shouldFailWhenLastStepReturnsNull() {
        ChainStep chain = new ChainStep("knowledge-chain", List.of(new StubStep("null-last", s -> null)));

        assertThrows(AiServiceException.class, () -> chain.execute("test"));
    }

    static class StubStep implements WorkflowStep {
        private final String stepName;
        private final Function<String, String> fn;

        StubStep(String stepName, Function<String, String> fn) {
            this.stepName = stepName;
            this.fn = fn;
        }

        @Override
        public String execute(String input) {
            return fn.apply(input);
        }

        @Override
        public String name() {
            return stepName;
        }
    }
}
