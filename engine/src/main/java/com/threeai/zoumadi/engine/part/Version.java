// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.threeai.zoumadi.engine.expression.Expression;
import com.threeai.zoumadi.engine.expression.Node;
import com.threeai.zoumadi.engine.expression.Parameter;
import com.threeai.zoumadi.engine.expression.TimerTime;
import com.threeai.zoumadi.engine.workflow.Step;
import com.threeai.zoumadi.engine.workflow.Workflow;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.threeai.zoumadi.engine.part.Forms.JSON;

/**
 * A workflow version as part one writes it under {@code rec.1.ver.<workflow>.<n>}, in its form of
 * {@code api/asyncapi.yaml}: the file as the load carried it, the workflow reader's form of it, its number and the
 * load that created it. It never changes once written, so a copy read once stays true.
 */
final class Version {

    final String workflow;
    final long number;
    final long load;
    final String bpmn;
    final List<Step> steps;
    private final Map<String, Step> byId = new HashMap<>();
    private final Map<String, Step.Catch> events = new HashMap<>();
    private final Map<String, Step.Deadline> deadlines = new HashMap<>();
    private final Map<String, Node> nodes = new HashMap<>();

    private Version(String workflow, long number, long load, String bpmn, List<Step> steps) {
        this.workflow = workflow;
        this.number = number;
        this.load = load;
        this.bpmn = bpmn;
        this.steps = List.copyOf(steps);
        for (Step step : steps) {
            byId.put(step.id(), step);
            for (Step.Catch event : step.catches()) events.put(event.event(), event);
            for (Step.Deadline deadline : step.deadlines()) deadlines.put(deadline.event(), deadline);
        }
    }

    static String subject(String workflow, long number) {
        return "rec.1.ver." + workflow + "." + number;
    }

    /** The record of the version {@code number} of the workflow, which the load at {@code load} creates from the file. */
    static byte[] record(Workflow workflow, long number, long load, String file) {
        ObjectNode node = JSON.createObjectNode().put("kind", "version").put("workflow", workflow.name())
                .put("version", number).put("load", load).put("bpmn", file);
        ArrayNode steps = node.putArray("steps");
        for (Step step : workflow.steps()) {
            ObjectNode written = steps.addObject().put("step", step.id()).put("what", step.what().name());
            switch (step.what()) {
                case TASK -> {
                    written.put("next", step.next()).put("type", step.type()).put("tries", step.tries())
                            .put("wait", step.waitTime().toString());
                    parameters(written, "inputs", step.inputs());
                    parameters(written, "outputs", step.outputs());
                    catches(written, step.catches());
                    deadlines(written, step.deadlines());
                }
                case GATEWAY -> {
                    ArrayNode paths = written.putArray("paths");
                    for (Step.Path path : step.paths()) {
                        ObjectNode out = paths.addObject().put("path", path.id()).put("to", path.to());
                        if (path.condition() != null) out.put("condition", path.condition());
                    }
                    if (step.defaultPath() != null) written.put("default", step.defaultPath());
                }
                case CALL -> {
                    written.put("next", step.next()).put("workflow", step.workflow()).put("binding", step.binding().name());
                    if (step.version() != null) written.put("version", step.version());
                    copies(written, "in", step.in());
                    copies(written, "out", step.out());
                    catches(written, step.catches());
                    deadlines(written, step.deadlines());
                }
                case TIMER -> time(written.put("next", step.next()), step.time());
                case END -> {
                    if (step.error() != null) {
                        ObjectNode error = written.putObject("error").put("code", step.error().code());
                        if (step.error().detail() != null) error.put("detail", step.error().detail());
                    }
                }
            }
        }
        return Forms.bytes(node);
    }

    /** A task's or a call's error events, when it has any. */
    private static void catches(ObjectNode step, List<Step.Catch> catches) {
        if (catches.isEmpty()) return;
        ArrayNode list = step.putArray("catches");
        for (Step.Catch caught : catches) {
            ObjectNode written = list.addObject().put("event", caught.event());
            if (caught.code() != null) written.put("code", caught.code());
            written.put("to", caught.to());
            if (caught.codeItem() != null) written.put("codeItem", caught.codeItem());
            if (caught.detailItem() != null) written.put("detailItem", caught.detailItem());
        }
    }

    /** A task's or a call's deadlines, when it has any. */
    private static void deadlines(ObjectNode step, List<Step.Deadline> deadlines) {
        if (deadlines.isEmpty()) return;
        ArrayNode list = step.putArray("deadlines");
        for (Step.Deadline deadline : deadlines) {
            time(list.addObject().put("event", deadline.event()), deadline.time()).put("to", deadline.to());
        }
    }

    /** The node with a timer event's time, its text under its place. */
    private static ObjectNode time(ObjectNode node, TimerTime time) {
        node.putObject("time").put(place(time.place()), time.text());
        return node;
    }

    private static String place(TimerTime.Place place) {
        return place == TimerTime.Place.DURATION ? "duration" : "date";
    }

    /** A call's copies under {@code name}, when it has any. */
    private static void copies(ObjectNode step, String name, List<Step.Copy> copies) {
        if (copies.isEmpty()) return;
        ArrayNode list = step.putArray(name);
        for (Step.Copy copy : copies) list.addObject().put("source", copy.source()).put("target", copy.target());
    }

    /** A task's parameters under {@code name}, when it has any. */
    private static void parameters(ObjectNode step, String name, List<Step.Parameter> parameters) {
        if (parameters.isEmpty()) return;
        ArrayNode list = step.putArray(name);
        for (Step.Parameter parameter : parameters) list.addObject().put("name", parameter.name()).put("body", parameter.body());
    }

    /** The version whose record is under {@code subject}, or null when the record is not in its form. */
    static Version read(String subject, byte[] data) {
        String[] tokens = subject.split("\\.");
        JsonNode node = Forms.read(data);
        if (node == null || !node.isObject() || tokens.length < 5) return null;
        String workflow = String.join(".", Arrays.copyOfRange(tokens, 3, tokens.length - 1));
        String number = tokens[tokens.length - 1];
        if (!"version".equals(node.path("kind").asText()) || !node.path("workflow").asText().equals(workflow)
                || !node.path("version").isIntegralNumber() || !node.path("version").asText().equals(number)
                || !node.path("load").isIntegralNumber() || !node.path("bpmn").isTextual()
                || !node.path("steps").isArray() || node.path("steps").isEmpty()) {
            return null;
        }
        List<Step> steps = new ArrayList<>();
        for (JsonNode step : node.get("steps")) {
            Step read = step(step);
            if (read == null) return null;
            steps.add(read);
        }
        Version version = new Version(workflow, node.get("version").asLong(), node.get("load").asLong(),
                node.get("bpmn").asText(), steps);
        return version.whole() && version.readable() ? version : null;
    }

    /** Reads each condition and each parameter once; whether every one is in the language, as the load found it. */
    private boolean readable() {
        for (Step step : steps) {
            for (Step.Path path : step.paths()) {
                if (path.condition() != null && !keep(path.condition(), Expression.condition(path.condition()))) return false;
            }
            for (List<Step.Parameter> parameters : List.of(step.inputs(), step.outputs())) {
                for (Step.Parameter parameter : parameters) {
                    if (!keep(parameter.body(), Parameter.read(parameter.body()))) return false;
                }
            }
        }
        return true;
    }

    private boolean keep(String text, Expression.Read read) {
        if (!(read instanceof Expression.Accepted accepted)) return false;
        nodes.put(text, accepted.node());
        return true;
    }

    /** What the condition or the parameter's body {@code text} of one of the version's steps reads as. */
    Node node(String text) {
        Node node = nodes.get(text);
        if (node == null) throw new IllegalStateException("The version holds no such expression");
        return node;
    }

    /** Whether every path of the version's steps leads to one of them. */
    private boolean whole() {
        for (Step step : steps) {
            if (step.next() != null && !byId.containsKey(step.next())) return false;
            for (Step.Path path : step.paths()) {
                if (!byId.containsKey(path.to())) return false;
            }
            for (Step.Catch caught : step.catches()) {
                if (!byId.containsKey(caught.to())) return false;
            }
            for (Step.Deadline deadline : step.deadlines()) {
                if (!byId.containsKey(deadline.to())) return false;
            }
        }
        return true;
    }

    private static Step step(JsonNode node) {
        String id = node.path("step").asText();
        if (!node.path("step").isTextual() || id.isEmpty()) return null;
        String next = node.path("next").asText();
        switch (node.path("what").asText()) {
            case "TASK" -> {
                List<Step.Parameter> inputs = parameters(node.get("inputs"));
                List<Step.Parameter> outputs = parameters(node.get("outputs"));
                List<Step.Catch> catches = catches(node.get("catches"));
                List<Step.Deadline> deadlines = deadlines(node.get("deadlines"));
                if (next.isEmpty() || inputs == null || outputs == null || catches == null || deadlines == null
                        || !node.path("type").isTextual() || !node.path("tries").isIntegralNumber()
                        || node.get("tries").asLong() < 1 || node.get("tries").asLong() > Integer.MAX_VALUE
                        || !node.path("wait").isTextual() || !Forms.DURATION.matcher(node.get("wait").asText()).matches()) {
                    return null;
                }
                return Step.task(id, node.get("type").asText(), node.get("tries").asInt(),
                        Duration.parse(node.get("wait").asText())).with(inputs, outputs).to(next).catching(catches)
                        .until(deadlines);
            }
            case "GATEWAY" -> {
                return gateway(id, node);
            }
            case "CALL" -> {
                Step.Binding binding;
                try {
                    binding = Step.Binding.valueOf(node.path("binding").asText());
                } catch (IllegalArgumentException e) {
                    return null;
                }
                // A call by number, and one for the version loaded together with it, name the version it starts.
                boolean numbered = node.path("version").isIntegralNumber() && node.get("version").asLong() >= 1;
                if (!node.path("workflow").isTextual() || binding != Step.Binding.LATEST && !numbered) return null;
                List<Step.Copy> in = copies(node.get("in"));
                List<Step.Copy> out = copies(node.get("out"));
                List<Step.Catch> catches = catches(node.get("catches"));
                List<Step.Deadline> deadlines = deadlines(node.get("deadlines"));
                if (next.isEmpty() || in == null || out == null || catches == null || deadlines == null) return null;
                return Step.call(id, node.get("workflow").asText(), binding,
                        binding == Step.Binding.LATEST ? null : node.get("version").asLong(), in, out).to(next)
                        .catching(catches).until(deadlines);
            }
            case "TIMER" -> {
                TimerTime time = time(node.get("time"));
                return next.isEmpty() || time == null ? null : Step.timer(id, time).to(next);
            }
            case "END" -> {
                JsonNode error = node.get("error");
                if (error == null) return Step.end(id);
                JsonNode detail = error.get("detail");
                if (!error.isObject() || !named(error.get("code")) || detail != null && !detail.isTextual()) return null;
                return Step.end(id, new Step.EndError(error.get("code").asText(), detail == null ? null : detail.asText()));
            }
            default -> {
                return null;
            }
        }
    }

    /** A gateway as its record holds it, or null: at least one path, and a default that is one of them. */
    private static Step gateway(String id, JsonNode node) {
        if (!node.path("paths").isArray() || node.get("paths").isEmpty()) return null;
        boolean standard = node.has("default");
        boolean found = false;
        List<Step.Path> paths = new ArrayList<>();
        for (JsonNode path : node.get("paths")) {
            JsonNode condition = path.get("condition");
            if (!path.path("path").isTextual() || !path.path("to").isTextual() || condition != null && !condition.isTextual()) {
                return null;
            }
            found |= standard && path.get("path").equals(node.get("default"));
            paths.add(new Step.Path(path.get("path").asText(), path.get("to").asText(),
                    condition == null ? null : condition.asText()));
        }
        return standard == found ? Step.gateway(id, paths, standard ? node.get("default").asText() : null) : null;
    }

    /**
     * A task's or a call's error events as its record holds them, none when it holds none; null when they are not in
     * their form: at least one, each with its event and the step it leads to, and a code and items of at least one
     * character where it names them.
     */
    private static List<Step.Catch> catches(JsonNode list) {
        if (list == null) return List.of();
        if (!list.isArray() || list.isEmpty()) return null;
        List<Step.Catch> catches = new ArrayList<>();
        for (JsonNode caught : list) {
            if (!named(caught.get("event")) || !named(caught.get("to")) || caught.has("code") && !named(caught.get("code"))
                    || caught.has("codeItem") && !named(caught.get("codeItem"))
                    || caught.has("detailItem") && !named(caught.get("detailItem"))) {
                return null;
            }
            catches.add(new Step.Catch(caught.get("event").asText(), text(caught.get("code")), caught.get("to").asText(),
                    text(caught.get("codeItem")), text(caught.get("detailItem"))));
        }
        return catches;
    }

    /**
     * A task's or a call's deadlines as its record holds them, none when it holds none; null when they are not in their
     * form: at least one, each with its event, its time and the step it leads to.
     */
    private static List<Step.Deadline> deadlines(JsonNode list) {
        if (list == null) return List.of();
        if (!list.isArray() || list.isEmpty()) return null;
        List<Step.Deadline> deadlines = new ArrayList<>();
        for (JsonNode deadline : list) {
            TimerTime time = time(deadline.get("time"));
            if (!named(deadline.get("event")) || !named(deadline.get("to")) || time == null) return null;
            deadlines.add(new Step.Deadline(deadline.get("event").asText(), time, deadline.get("to").asText()));
        }
        return deadlines;
    }

    /** A timer event's time, read once with its version; null when it is not one time that reads as the load found it. */
    private static TimerTime time(JsonNode node) {
        if (node == null || !node.isObject() || node.size() != 1) return null;
        for (TimerTime.Place place : TimerTime.Place.values()) {
            JsonNode text = node.get(place(place));
            if (text != null && text.isTextual() && TimerTime.read(place, text.asText()) instanceof TimerTime.Accepted read) {
                return read.time();
            }
        }
        return null;
    }

    /** Whether {@code node} is a text of at least one character. */
    private static boolean named(JsonNode node) {
        return node != null && node.isTextual() && !node.asText().isEmpty();
    }

    private static String text(JsonNode node) {
        return node == null ? null : node.asText();
    }

    /** A task's parameters as its record holds them, none when it holds none; null when they are not in their form. */
    private static List<Step.Parameter> parameters(JsonNode list) {
        if (list == null) return List.of();
        if (!list.isArray()) return null;
        List<Step.Parameter> parameters = new ArrayList<>();
        for (JsonNode parameter : list) {
            if (!parameter.path("name").isTextual() || !parameter.path("body").isTextual()) return null;
            parameters.add(new Step.Parameter(parameter.get("name").asText(), parameter.get("body").asText()));
        }
        return parameters;
    }

    /** A call's copies as its record holds them, none when it holds none; null when they are not in their form. */
    private static List<Step.Copy> copies(JsonNode list) {
        if (list == null) return List.of();
        if (!list.isArray()) return null;
        List<Step.Copy> copies = new ArrayList<>();
        for (JsonNode copy : list) {
            if (!copy.path("source").isTextual() || !copy.path("target").isTextual()) return null;
            copies.add(new Step.Copy(copy.get("source").asText(), copy.get("target").asText()));
        }
        return copies;
    }

    /** The step an instance of the version stands at first. */
    Step first() {
        return steps.get(0);
    }

    /** The step of the version whose id is {@code id}, or null. */
    Step at(String id) {
        return byId.get(id);
    }

    /**
     * The step that the path of {@code id} leads to, an error event or a deadline of a step of the version: at a call,
     * an instance stands at the event that caught or that ended the call until it moves on. Null when {@code id} is
     * neither.
     */
    Step afterEvent(String id) {
        if (events.containsKey(id)) return at(events.get(id).to());
        return deadlines.containsKey(id) ? at(deadlines.get(id).to()) : null;
    }

    /**
     * The error event of {@code step} that catches an error of {@code code}: the one with that code, and otherwise the
     * one that catches every code; null when the step has neither.
     */
    static Step.Catch catching(Step step, String code) {
        Step.Catch every = null;
        for (Step.Catch event : step.catches()) {
            if (code.equals(event.code())) return event;
            if (event.code() == null) every = event;
        }
        return every;
    }

    /** The step the task, the call or the timer event {@code id} leads to, or null when {@code id} is none of them. */
    Step after(String id) {
        Step step = at(id);
        return step == null || step.next() == null ? null : at(step.next());
    }
}
