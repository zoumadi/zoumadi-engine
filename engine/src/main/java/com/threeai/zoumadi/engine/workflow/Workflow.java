// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.workflow;

import java.util.List;

/**
 * A workflow as the workflow reader read it from its file: its name, the process's id, and its steps after the start
 * event in the order of their line, the end event last.
 */
public record Workflow(String name, List<Step> steps) implements WorkflowReader.Read {

    public Workflow {
        steps = List.copyOf(steps);
    }
}
