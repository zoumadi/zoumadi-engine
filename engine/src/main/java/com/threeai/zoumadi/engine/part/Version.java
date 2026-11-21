// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.threeai.zoumadi.engine.workflow.Step;
import com.threeai.zoumadi.engine.workflow.Workflow;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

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

    private Version(String workflow, long number, long load, String bpmn, List<Step> steps) {
        this.workflow = workflow;
        this.number = number;
        this.load = load;
        this.bpmn = bpmn;
        this.steps = List.copyOf(steps);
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
                case TASK -> written.put("type", step.type()).put("tries", step.tries())
                        .put("wait", step.waitTime().toString());
                case CALL -> {
                    written.put("workflow", step.workflow()).put("binding", step.binding().name());
                    if (step.version() != null) written.put("version", step.version());
                    copies(written, "in", step.in());
                    copies(written, "out", step.out());
                }
                case END -> {
                }
            }
        }
        return Forms.bytes(node);
    }

    /** A call's copies under {@code name}, when it has any. */
    private static void copies(ObjectNode step, String name, List<Step.Copy> copies) {
        if (copies.isEmpty()) return;
        ArrayNode list = step.putArray(name);
        for (Step.Copy copy : copies) list.addObject().put("source", copy.source()).put("target", copy.target());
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
        if (steps.get(steps.size() - 1).what() != Step.What.END) return null;
        return new Version(workflow, node.get("version").asLong(), node.get("load").asLong(), node.get("bpmn").asText(),
                steps);
    }

    private static Step step(JsonNode node) {
        String id = node.path("step").asText();
        if (!node.path("step").isTextual() || id.isEmpty()) return null;
        switch (node.path("what").asText()) {
            case "TASK" -> {
                if (!node.path("type").isTextual() || !node.path("tries").isIntegralNumber()
                        || node.get("tries").asLong() < 1 || node.get("tries").asLong() > Integer.MAX_VALUE
                        || !node.path("wait").isTextual() || !Forms.DURATION.matcher(node.get("wait").asText()).matches()) {
                    return null;
                }
                return Step.task(id, node.get("type").asText(), node.get("tries").asInt(),
                        Duration.parse(node.get("wait").asText()));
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
                if (in == null || out == null) return null;
                return Step.call(id, node.get("workflow").asText(), binding,
                        binding == Step.Binding.LATEST ? null : node.get("version").asLong(), in, out);
            }
            case "END" -> {
                return Step.end(id);
            }
            default -> {
                return null;
            }
        }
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
        for (Step step : steps) {
            if (step.id().equals(id)) return step;
        }
        return null;
    }

    /** The step after {@code id} in the version's line, or null when {@code id} is its end or none of its steps. */
    Step after(String id) {
        for (int k = 0; k < steps.size() - 1; k++) {
            if (steps.get(k).id().equals(id)) return steps.get(k + 1);
        }
        return null;
    }
}
