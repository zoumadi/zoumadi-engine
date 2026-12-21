// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.workflow;

import java.time.Duration;
import java.util.List;

/**
 * A step of a workflow, as the workflow reader reads it from the file:
 * a service task with its job type, its tries, its wait and its parameters; a call with the workflow and the version it
 * starts and the data it copies in and out; an exclusive gateway with its paths; or an end event. A workflow version
 * keeps its steps in this form.
 *
 * @param id          the element's id in the file, where an instance stands while it is at the step
 * @param what        which of the four it is
 * @param next        the step a task or a call leads to; null otherwise
 * @param type        a task's job type, its {@code camunda:topic}; null otherwise
 * @param tries       a task's tries in all, from its retry cycle or the product's default; 0 otherwise
 * @param waitTime    a task's wait before each new try, from its retry cycle or the product's default; null otherwise
 * @param inputs      a task's input parameters, in the order of the file; empty otherwise
 * @param outputs     a task's output parameters, in the order of the file; empty otherwise
 * @param workflow    the workflow a call starts; null otherwise
 * @param binding     the version a call starts; null otherwise
 * @param version     the number of the version a call starts by number, or of the one loaded together with it once the
 *                    load has given it; null otherwise
 * @param in          a call's {@code camunda:in} items, in the order of the file; empty otherwise
 * @param out         a call's {@code camunda:out} items, in the order of the file; empty otherwise
 * @param paths       a gateway's paths out, in the order of the file; empty otherwise
 * @param defaultPath the id of a gateway's default path; null when it has none, and otherwise
 */
public record Step(String id, What what, String next, String type, int tries, Duration waitTime, List<Parameter> inputs,
                   List<Parameter> outputs, String workflow, Binding binding, Long version, List<Copy> in, List<Copy> out,
                   List<Path> paths, String defaultPath) {

    public enum What { TASK, CALL, GATEWAY, END }

    /** The version a call starts: the latest, the one its number names, or the one loaded together. */
    public enum Binding { LATEST, NUMBER, LOAD }

    /** One data item a call copies: its name in the instance it comes from, and in the one it goes to. */
    public record Copy(String source, String target) {
    }

    /** One parameter of a task: the name of the item it gives, and its body as the file writes it, empty for none. */
    public record Parameter(String name, String body) {
    }

    /** One path out of a gateway: its id, the step it leads to, and its condition as the file writes it, or null. */
    public record Path(String id, String to, String condition) {
    }

    public Step {
        inputs = List.copyOf(inputs);
        outputs = List.copyOf(outputs);
        in = List.copyOf(in);
        out = List.copyOf(out);
        paths = List.copyOf(paths);
    }

    public static Step task(String id, String type, int tries, Duration waitTime) {
        return new Step(id, What.TASK, null, type, tries, waitTime, List.of(), List.of(), null, null, null, List.of(),
                List.of(), List.of(), null);
    }

    public static Step call(String id, String workflow, Binding binding, Long version) {
        return call(id, workflow, binding, version, List.of(), List.of());
    }

    public static Step call(String id, String workflow, Binding binding, Long version, List<Copy> in, List<Copy> out) {
        return new Step(id, What.CALL, null, null, 0, null, List.of(), List.of(), workflow, binding, version, in, out,
                List.of(), null);
    }

    public static Step gateway(String id, List<Path> paths, String defaultPath) {
        return new Step(id, What.GATEWAY, null, null, 0, null, List.of(), List.of(), null, null, null, List.of(), List.of(),
                paths, defaultPath);
    }

    public static Step end(String id) {
        return new Step(id, What.END, null, null, 0, null, List.of(), List.of(), null, null, null, List.of(), List.of(),
                List.of(), null);
    }

    /** This task or call, leading to the step {@code next}. */
    public Step to(String next) {
        return new Step(id, what, next, type, tries, waitTime, inputs, outputs, workflow, binding, version, in, out, paths,
                defaultPath);
    }

    /** This task with its parameters. */
    public Step with(List<Parameter> inputs, List<Parameter> outputs) {
        return new Step(id, what, next, type, tries, waitTime, inputs, outputs, workflow, binding, version, in, out, paths,
                defaultPath);
    }

    /** This call for the version loaded together with it, naming the number the load gave that version. */
    public Step numbered(long number) {
        return new Step(id, what, next, type, tries, waitTime, inputs, outputs, workflow, binding, number, in, out, paths,
                defaultPath);
    }
}
