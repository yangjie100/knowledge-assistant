package com.knowledge.assistant.agent.workflow;

import com.knowledge.assistant.common.exception.AiServiceException;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

@Slf4j
public class ChainStep implements WorkflowStep {

    private final List<WorkflowStep> steps;
    private final String stepName;

    public ChainStep(String stepName, List<WorkflowStep> steps) {
        this.stepName = stepName;
        this.steps = steps;
    }

    @Override
    public String name() {
        return stepName;
    }

    @Override
    public String execute(String input) {
        String current = input;
        for (WorkflowStep step : steps) {
            current = step.execute(current);
            if (current == null || current.isBlank()) {
                // Null fed into the next step surfaces as an NPE or as a false success upstream
                log.warn("Chain step [{}] returned empty content", step.name());
                throw new AiServiceException("Chain step [" + step.name() + "] returned empty content");
            }
        }
        return current;
    }
}
