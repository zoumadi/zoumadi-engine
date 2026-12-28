// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.workflow;

import com.threeai.zoumadi.engine.expression.TimerTime;

import java.time.Duration;
import java.util.List;

/**
 * A step of a workflow, as the workflow reader reads it from the file:
 * a service task with its job type, its tries, its wait and its parameters; a call with the workflow and the version it
 * starts and the data it copies in and out; an exclusive gateway with its paths; a timer event in a path with its time; or
 * an end event, with its error when it is an error end event. A task and a call hold the error events and the deadlines
 * on them. A workflow version keeps its steps in this form.
 *
 * @param id          the element's id in the file, where an instance stands while it is at the step
 * @param what        which of the five it is
 * @param next        the step a task, a call or a timer event leads to; null otherwise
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
 * @param catches     the error events on a task or a call, in the order of the file; empty otherwise
 * @param error       the error an error end event gives; null for any other step
 * @param time        the time a timer event in a path waits for; null for any other step
 * @param deadlines   the timer events on a task or a call, in the order of the file; empty otherwise
 */
public record Step(String id, What what, String next, String type, int tries, Duration waitTime, List<Parameter> inputs,
                   List<Parameter> outputs, String workflow, Binding binding, Long version, List<Copy> in, List<Copy> out,
                   List<Path> paths, String defaultPath, List<Catch> catches, EndError error, TimerTime time,
                   List<Deadline> deadlines) {

    public enum What { TASK, CALL, GATEWAY, TIMER, END }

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

    /**
     * One error event on a task or a call.
     *
     * @param event      the event's id in the file, where an instance stands from a catch on its call until it moves on
     * @param code       the code it catches, compared as text; null when it catches every code
     * @param to         the step its path leads to
     * @param codeItem   the item it names for the caught error's code; null when it names none
     * @param detailItem the item it names for the caught error's detail; null when it names none
     */
    public record Catch(String event, String code, String to, String codeItem, String detailItem) {
    }

    /** The error of an error end event: its code, and the fixed detail its error gives, or null. */
    public record EndError(String code, String detail) {
    }

    /**
     * One deadline of a task or a call: an interrupting timer event on it.
     *
     * @param event the event's id in the file, where an instance stands from the end of its call until it moves on
     * @param time  its time
     * @param to    the step its path leads to
     */
    public record Deadline(String event, TimerTime time, String to) {
    }

    public Step {
        inputs = List.copyOf(inputs);
        outputs = List.copyOf(outputs);
        in = List.copyOf(in);
        out = List.copyOf(out);
        paths = List.copyOf(paths);
        catches = List.copyOf(catches);
        deadlines = List.copyOf(deadlines);
    }

    public static Step task(String id, String type, int tries, Duration waitTime) {
        return new Step(id, What.TASK, null, type, tries, waitTime, List.of(), List.of(), null, null, null, List.of(),
                List.of(), List.of(), null, List.of(), null, null, List.of());
    }

    public static Step call(String id, String workflow, Binding binding, Long version) {
        return call(id, workflow, binding, version, List.of(), List.of());
    }

    public static Step call(String id, String workflow, Binding binding, Long version, List<Copy> in, List<Copy> out) {
        return new Step(id, What.CALL, null, null, 0, null, List.of(), List.of(), workflow, binding, version, in, out,
                List.of(), null, List.of(), null, null, List.of());
    }

    public static Step gateway(String id, List<Path> paths, String defaultPath) {
        return new Step(id, What.GATEWAY, null, null, 0, null, List.of(), List.of(), null, null, null, List.of(), List.of(),
                paths, defaultPath, List.of(), null, null, List.of());
    }

    public static Step end(String id) {
        return end(id, null);
    }

    /** An error end event that gives {@code error}, or an end event when it is null. */
    public static Step end(String id, EndError error) {
        return new Step(id, What.END, null, null, 0, null, List.of(), List.of(), null, null, null, List.of(), List.of(),
                List.of(), null, List.of(), error, null, List.of());
    }

    /** A timer event in a path. */
    public static Step timer(String id, TimerTime time) {
        return new Step(id, What.TIMER, null, null, 0, null, List.of(), List.of(), null, null, null, List.of(), List.of(),
                List.of(), null, List.of(), null, time, List.of());
    }

    /** This task, call or timer event, leading to the step {@code next}. */
    public Step to(String next) {
        return new Step(id, what, next, type, tries, waitTime, inputs, outputs, workflow, binding, version, in, out, paths,
                defaultPath, catches, error, time, deadlines);
    }

    /** This task or call with its error events, in the order of the file. */
    public Step catching(List<Catch> catches) {
        return new Step(id, what, next, type, tries, waitTime, inputs, outputs, workflow, binding, version, in, out, paths,
                defaultPath, catches, error, time, deadlines);
    }

    /** This task or call with its deadlines, in the order of the file. */
    public Step until(List<Deadline> deadlines) {
        return new Step(id, what, next, type, tries, waitTime, inputs, outputs, workflow, binding, version, in, out, paths,
                defaultPath, catches, error, time, deadlines);
    }

    /** This task with its parameters. */
    public Step with(List<Parameter> inputs, List<Parameter> outputs) {
        return new Step(id, what, next, type, tries, waitTime, inputs, outputs, workflow, binding, version, in, out, paths,
                defaultPath, catches, error, time, deadlines);
    }

    /** This call for the version loaded together with it, naming the number the load gave that version. */
    public Step numbered(long number) {
        return new Step(id, what, next, type, tries, waitTime, inputs, outputs, workflow, binding, number, in, out, paths,
                defaultPath, catches, error, time, deadlines);
    }
}
