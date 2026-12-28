// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.threeai.zoumadi.engine.workflow.Step;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.threeai.zoumadi.engine.part.Forms.JSON;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * No reason, cause or fault quotes a value of its command (T-I4): a refusal's reason,
 * an incident's cause and a fault name items, steps, elements and limits. Every refusal, incident and fault the part
 * processor gives is made once here, with a marker in every value its command carries — data, a correlation key, a
 * request identity, a failure text, a business error, a record that cannot be read, a workflow file — and no reason
 * the decision writes holds the marker. The codes made are every code the decisions' source names.
 */
class NoValueInAReasonTest {

    private static final String MARK = "Qz7Mark";
    private static final String ITEM = "{\"type\":\"String\",\"value\":\"" + MARK + "\"}";
    private static final Decision.Limits LIMITS = Decision.Limits.of(256 * 1024, 512 * 1024, 2048, 255, 1024 * 1024);
    private static final Step CHECK = Step.task("Check", "check", 1, Duration.ofSeconds(10));
    private static final Step END = Step.end("End");
    private static final String BPMN = "http://www.omg.org/spec/BPMN/20100524/MODEL";
    private static final Pattern CODE = Pattern.compile("\"([A-Z]{3}_[A-Z_]+[A-Z])\"");

    private final Set<String> made = new TreeSet<>();
    private final List<String> reasons = new ArrayList<>();
    private Store store;
    private long position = 10;

    @Test
    void noReasonCauseOrFaultQuotesAValueOfItsCommand() throws Exception {
        store = new Store(3, new Head("n1", 1L, 9));
        store.load("orders", 1, CHECK, END);
        store.load("caller", 1, Step.call("Pay", "missing", Step.Binding.LATEST, null), END);

        // What every command is checked for first.
        decide("cmd.3.restrict.operator-1", MARK);
        decide("cmd.3.restrict.operator-1", "{\"instance\":\"" + MARK + "\"}");
        decide("cmd.3.other.operator-1", "{\"instance\":\"3-1-1\",\"note\":\"" + MARK + "\"}");
        // A start's checks.
        decide("cmd.3.start.caller-1.orders", "{\"data\":{\"a\":" + ITEM + "}}");
        decide("cmd.3.start.caller-1.orders", "{\"requestId\":\"" + MARK + "!\"}");
        decide("cmd.3.start.caller-1.nothing", "{\"requestId\":\"r\",\"data\":{\"a\":" + ITEM + "}}");
        decide("cmd.3.start.caller-1.orders", "{\"requestId\":\"r\",\"correlationKey\":\"" + MARK.repeat(40) + "\"}");
        decide("cmd.3.start.caller-1.orders", "{\"requestId\":\"r\",\"data\":{\"\":" + ITEM + "}}");
        decide("cmd.3.start.caller-1.orders", "{\"requestId\":\"r\",\"data\":{\"a\":{\"type\":\"Odd\",\"value\":\""
                + MARK + "\"}}}");
        decide("cmd.3.start.caller-1.orders", "{\"requestId\":\"r\",\"data\":{\"a\":{\"type\":\"String\",\"value\":\""
                + MARK.repeat(20) + "\"}}}", Decision.Limits.of(100, 512 * 1024, 2048, 255, 1024 * 1024));
        decide("cmd.3.start.caller-1.orders", "{\"requestId\":\"r\",\"data\":{\"a\":{\"type\":\"String\",\"value\":\""
                + MARK.repeat(20) + "\"}}}", Decision.Limits.of(256 * 1024, 60, 2048, 255, 1024 * 1024));
        // A worker's commands.
        String order = start("orders");
        String job = order + "-" + order.split("-")[1];
        decide("cmd.3.done.worker-1.check", report(order, "Check", order + "-99", 1, ",\"data\":{\"a\":" + ITEM + "}"));
        decide("cmd.3.done.worker-1.check", report(order, "Other", job, 1, ",\"data\":{\"a\":" + ITEM + "}"));
        decide("cmd.3.done.worker-1.check", report(order, "Check", job, 2, ",\"data\":{\"a\":" + ITEM + "}"));
        decide("cmd.3.done.worker-1.check", "{\"instance\":\"" + order + "\",\"step\":\"Check\",\"job\":\"" + job
                + "\",\"data\":{\"a\":" + ITEM + "}}");
        decide("cmd.3.restrict.operator-1", "{\"instance\":\"" + order + "\"}");
        decide("cmd.3.done.worker-1.check", report(order, "Check", job, 1, ",\"data\":{\"a\":" + ITEM + "}"));
        decide("cmd.3.lift.operator-1", "{\"instance\":\"" + order + "\"}");
        decide("cmd.3.failure.worker-1.check", report(order, "Check", job, tryOf(order, job),
                ",\"failureText\":\"" + MARK + "\""));
        String erring = start("orders");
        String erringJob = erring + "-" + erring.split("-")[1];
        decide("cmd.3.error.worker-1.check", report(erring, "Check", erringJob, 1, ",\"errorCode\":\"" + MARK
                + "\",\"errorDetail\":\"" + MARK + "\""));
        // A call to a workflow not loaded.
        start("caller");
        // Expressions that give no value on a marked item, and a gateway with no path left.
        String marked = "\"" + MARK + "\"";
        store.load("gate", 1, Step.gateway("Gate", List.of(Walk.path("p", "End", "${a > 1 || a == " + marked + "}")), null), END);
        start("gate");
        store.load("closed", 1, Step.gateway("Gate", List.of(Walk.path("p", "End", "${a != " + marked + "}")), null), END);
        start("closed");
        store.load("input", 1, CHECK.with(List.of(new Step.Parameter("i", "${!a}")), List.of()), END);
        start("input");
        store.load("output", 1, CHECK.with(List.of(), List.of(new Step.Parameter("o", "${r && a}"))), END);
        String giving = start("output");
        String givingJob = giving + "-" + giving.split("-")[1];
        decide("cmd.3.done.worker-1.check", report(giving, "Check", givingJob, 1, ",\"data\":{\"r\":" + ITEM + "}"));
        // A timer event whose time the marked item gives, and one that orders it.
        store.load("pause", 1, Step.timer("Pause", Loaded.date("${a}")), END);
        start("pause");
        store.load("late", 1, CHECK.until(List.of(new Step.Deadline("Late", Loaded.date("${a > 1}"), "End"))), END);
        start("late");
        // A business error an event of its task catches, the code, the detail and the data marked: its output gives no
        // value on the code, and its catch would take the instance over the instance limit.
        store.load("caught", 1, CHECK.with(List.of(), List.of(new Step.Parameter("o", "${code > 1}")))
                .catching(List.of(new Step.Catch("E", null, "End", "code", "detail"))), END);
        store.load("over", 1, CHECK.catching(List.of(new Step.Catch("E", null, "End", "code", "detail"))), END);
        String marks = ",\"errorCode\":\"" + MARK + "\",\"errorDetail\":\"" + MARK + "\",\"data\":{\"a\":" + ITEM + "}";
        String caught = start("caught");
        decide("cmd.3.error.worker-1.check", report(caught, "Check", caught + "-" + caught.split("-")[1], 1, marks));
        String over = start("over");
        decide("cmd.3.error.worker-1.check", report(over, "Check", over + "-" + over.split("-")[1], 1, marks),
                Decision.Limits.of(256 * 1024, 60, 2048, 255, 1024 * 1024));
        decide("cmd.3.error.worker-1.check", report(over, "Check", over + "-" + over.split("-")[1], 1,
                ",\"errorCode\":\"" + MARK + "\",\"data\":{\"a\":{\"type\":\"Odd\",\"value\":\"" + MARK + "\"}}"));
        decide("cmd.3.start.caller-1.orders", "{\"requestId\":\"r\",\"data\":{\"a\":" + ITEM.replace("String", "Date") + "}}");
        // A record that cannot be read, and what it holds.
        store.put("rec.3.inst.3-77-1.orders", (MARK + " not json").getBytes(StandardCharsets.UTF_8));
        decide("cmd.3.restrict.operator-1", "{\"instance\":\"3-77-1\"}");

        // A load's checks, on part one.
        store = new Store(1, new Head("n1", 1L, 9));
        load("<?xml version=\"1.0\"?><bpmn:definitions xmlns:bpmn=\"" + BPMN + "\">" + MARK);
        load(wrap("a", "<bpmn:userTask id=\"Check\"><bpmn:documentation>" + MARK + "</bpmn:documentation>"
                + "</bpmn:userTask>"));
        load(wrap("bad id", task("check")));
        load(wrap("b", task("_check")));
        load(wrap("c", task("check*")));
        load(wrap("d", task("check")), wrap("d", task("check")));
        load(call("e", "missing"));
        load(wrap("f", task("check").replace("/>", "><bpmn:extensionElements><camunda:inputOutput>"
                + "<camunda:inputParameter name=\"a\">${" + MARK + ".part}</camunda:inputParameter></camunda:inputOutput>"
                + "</bpmn:extensionElements></bpmn:serviceTask>")));
        // A step's second error event for one code, the code marked.
        String event = "<bpmn:boundaryEvent id=\"E%s\" attachedToRef=\"Check\"><bpmn:errorEventDefinition errorRef=\"e\"/>"
                + "</bpmn:boundaryEvent><bpmn:sequenceFlow id=\"e%s\" sourceRef=\"E%s\" targetRef=\"End\"/>";
        load(wrap("g", task("check") + event.replace("%s", "1") + event.replace("%s", "2"))
                .replace("<bpmn:process", "<bpmn:error id=\"e\" errorCode=\"" + MARK + "\"/><bpmn:process"));

        assertEquals(List.of(), reasons.stream().filter(r -> r.contains(MARK)).toList(), "a reason quotes a value");
        assertEquals(codesOfTheDecisions(), made, "every code the decisions give is made once here");
    }

    // ---- commands
    // ----------------------------------------------------------------------------------------------------

    private void decide(String subject, String body) throws Exception {
        decide(subject, body, LIMITS);
    }

    private Decision decide(String subject, String body, Decision.Limits limits) throws Exception {
        Decision d = store.decide(position++, subject, body, limits);
        for (Record record : d.records()) {
            JsonNode node;
            try {
                node = JSON.readTree(record.data());
            } catch (Exception e) {
                continue;
            }
            collect(node);
        }
        return d;
    }

    /** Every reason the record holds, and the code beside it: an outcome's, a load's refusals', an incident's, a fault's. */
    private void collect(JsonNode node) {
        if (node == null) return;
        if (node.isObject()) {
            if (node.has("reason")) reasons.add(node.get("reason").asText());
            if (node.has("code") && node.has("reason")) made.add(node.get("code").asText());
            node.fields().forEachRemaining(field -> collect(field.getValue()));
        } else if (node.isArray()) {
            for (JsonNode item : node) collect(item);
        }
    }

    /** A start of {@code workflow} carrying a marked datum and correlation key; the instance it makes. */
    private String start(String workflow) throws Exception {
        long at = position;
        decide("cmd.3.start.caller-1." + workflow, "{\"requestId\":\"r\",\"correlationKey\":\"" + MARK
                + "\",\"data\":{\"a\":" + ITEM + "}}");
        return "3-" + at + "-1";
    }

    private static String report(String instance, String step, String job, int attempt, String rest) {
        return "{\"instance\":\"" + instance + "\",\"step\":\"" + step + "\",\"job\":\"" + job + "\",\"try\":" + attempt
                + rest + "}";
    }

    private int tryOf(String instance, String job) throws Exception {
        return JSON.readTree(store.get("rec.3.job." + instance + "." + job + ".check")).get("try").asInt();
    }

    private void load(String... files) throws Exception {
        ArrayNode list = JSON.createArrayNode();
        for (String file : files) list.add(file);
        decide("cmd.1.load.operator-1", JSON.createObjectNode().set("files", list).toString());
    }

    private static String task(String type) {
        return "<bpmn:serviceTask id=\"Check\" camunda:type=\"external\" camunda:topic=\"" + type + "\"/>";
    }

    private static String wrap(String workflow, String step) {
        return head(workflow) + step + "<bpmn:endEvent id=\"End\"/>"
                + "<bpmn:sequenceFlow id=\"f1\" sourceRef=\"Start\" targetRef=\"Check\"/>"
                + "<bpmn:sequenceFlow id=\"f2\" sourceRef=\"Check\" targetRef=\"End\"/></bpmn:process></bpmn:definitions>";
    }

    private static String call(String workflow, String called) {
        return head(workflow) + "<bpmn:callActivity id=\"Check\" calledElement=\"" + called
                + "\" camunda:calledElementBinding=\"deployment\"/><bpmn:endEvent id=\"End\"/>"
                + "<bpmn:sequenceFlow id=\"f1\" sourceRef=\"Start\" targetRef=\"Check\"/>"
                + "<bpmn:sequenceFlow id=\"f2\" sourceRef=\"Check\" targetRef=\"End\"/></bpmn:process></bpmn:definitions>";
    }

    private static String head(String workflow) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><bpmn:definitions xmlns:bpmn=\"" + BPMN + "\" "
                + "xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" id=\"definitions\" targetNamespace=\"urn:test\">"
                + "<bpmn:process id=\"" + workflow + "\" isExecutable=\"true\"><bpmn:startEvent id=\"Start\"/>";
    }

    /** The codes the decisions' source names: the part processor's decisions and the workflow reader's refusals. */
    private static Set<String> codesOfTheDecisions() throws Exception {
        Set<String> codes = new TreeSet<>();
        for (String source : List.of("src/main/java/com/threeai/zoumadi/engine/part/Decide.java",
                "src/main/java/com/threeai/zoumadi/engine/workflow/WorkflowReader.java")) {
            Matcher m = CODE.matcher(Files.readString(Path.of(source)));
            while (m.find()) codes.add(m.group(1));
        }
        assertFalse(codes.isEmpty());
        return codes;
    }
}
