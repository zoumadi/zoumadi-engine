// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.workflow;

import java.time.Duration;
import java.util.List;

/**
 * A step of a workflow, as the workflow reader reads it from the file:
 * a service task with its job type, its tries and its wait; a call with the workflow and the version it starts and the
 * data it copies in and out; or the end event. A workflow version keeps its steps in this form.
 *
 * @param id       the element's id in the file, where an instance stands while it is at the step
 * @param what     which of the three it is
 * @param type     a task's job type, its {@code camunda:topic}; null otherwise
 * @param tries    a task's tries in all, from its retry cycle or the product's default; 0 otherwise
 * @param waitTime a task's wait before each new try, from its retry cycle or the product's default; null otherwise
 * @param workflow the workflow a call starts; null otherwise
 * @param binding  the version a call starts; null otherwise
 * @param version  the number of the version a call starts by number, or of the one loaded together with it once the
 *                 load has given it; null otherwise
 * @param in       a call's {@code camunda:in} items, in the order of the file; empty otherwise
 * @param out      a call's {@code camunda:out} items, in the order of the file; empty otherwise
 */
public record Step(String id, What what, String type, int tries, Duration waitTime, String workflow,
                   Binding binding, Long version, List<Copy> in, List<Copy> out) {

    public enum What { TASK, CALL, END }

    /** The version a call starts: the latest, the one its number names, or the one loaded together. */
    public enum Binding { LATEST, NUMBER, LOAD }

    /** One data item a call copies: its name in the instance it comes from, and in the one it goes to. */
    public record Copy(String source, String target) {
    }

    public Step {
        in = List.copyOf(in);
        out = List.copyOf(out);
    }

    public static Step task(String id, String type, int tries, Duration waitTime) {
        return new Step(id, What.TASK, type, tries, waitTime, null, null, null, List.of(), List.of());
    }

    public static Step call(String id, String workflow, Binding binding, Long version) {
        return call(id, workflow, binding, version, List.of(), List.of());
    }

    public static Step call(String id, String workflow, Binding binding, Long version, List<Copy> in, List<Copy> out) {
        return new Step(id, What.CALL, null, 0, null, workflow, binding, version, in, out);
    }

    public static Step end(String id) {
        return new Step(id, What.END, null, 0, null, null, null, null, List.of(), List.of());
    }
}
