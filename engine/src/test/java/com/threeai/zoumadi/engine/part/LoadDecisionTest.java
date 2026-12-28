// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.threeai.zoumadi.engine.workflow.Step;
import com.threeai.zoumadi.engine.workflow.Workflow;
import com.threeai.zoumadi.engine.workflow.WorkflowReader;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A load is decided by part one: whole or not at all,
 * each refused workflow named with its first failing check, and each workflow whose content differs from its latest
 * version given the next number.
 */
class LoadDecisionTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Head HEAD = new Head("n1", 3L, 6);
    private static final String LOAD = "cmd.1.load.operator-1";
    private static final Decision.Limits LIMITS = Decision.Limits.of(256 * 1024, 512 * 1024, 2048, 255, 1024 * 1024);
    private static final String BPMN = "http://www.omg.org/spec/BPMN/20100524/MODEL";

    @Test
    void theLoadsOwnFailuresAreCheckedInDm6sOrderAndNothingIsRead() throws Exception {
        for (String body : new String[] {"not json", "[1]", "{\"files\":\"one\"}", "{\"files\":[7]}", "{\"files\":[\"\"]}"}) {
            refused(1, LOAD, body, LIMITS, "VAL_ENVELOPE_UNDECODABLE");
        }
        refused(1, "cmd.1.load.operator-1.orders", files(file("a")), LIMITS, "VAL_COMMAND_CARRIER_MISMATCH");
        // Part one decides every load.
        refused(2, "cmd.2.load.operator-1", files(file("a")), LIMITS, "VAL_COMMAND_CARRIER_MISMATCH");
        refused(1, LOAD, "{}", LIMITS, "VAL_REQUIRED_FIELD");
        refused(1, LOAD, "{\"files\":[]}", LIMITS, "VAL_REQUIRED_FIELD");
        Decision.Limits small = Decision.Limits.of(100, 512 * 1024, 2048, 255, 1024 * 1024);
        refused(1, LOAD, files(file("a")), small, "VAL_PAYLOAD_TOO_LARGE");
        // The order of the four: a load that carries no file and is over the limit carries no file first.
        refused(1, LOAD, "{\"other\":\"" + "x".repeat(200) + "\"}", small, "VAL_REQUIRED_FIELD");
        for (String body : new String[] {"not json", "{}", files(file("a"))}) {
            Needs needs = Decide.needs(1, LOAD, bytes(body), small);
            assertTrue(needs.latest().isEmpty() && needs.files().isEmpty(), body);
        }
        assertEquals(Needs.NOTHING, Decide.needs(2, "cmd.2.load.operator-1", bytes(files(file("a"))), LIMITS));
    }

    @Test
    void aLoadWithARefusedWorkflowIsRefusedWholeNamingEachRefusedWorkflowTheFirstOnTop() throws Exception {
        String body = files(file("a"), dialect("b"), "not xml", file("a"), deploymentCall("c", "missing"), file("d"));
        Needs needs = Decide.needs(1, LOAD, bytes(body), LIMITS);
        assertTrue(needs.latest().isEmpty(), "a load that will be refused reads no version");
        assertEquals(6, needs.files().size());
        Decision d = Decide.of(1, 7, LOAD, bytes(body), HEAD, LIMITS, new Found(null, null, Map.of(), needs.files()),
                Steps.NONE);
        JsonNode outcome = refusedOutcome(d, "VAL_BPMN_DIALECT_VIOLATION");
        JsonNode refusals = outcome.get("refusals");
        assertEquals(4, refusals.size(), refusals.toString());
        assertEquals("b", refusals.get(0).get("workflow").asText());
        assertEquals("VAL_BPMN_DIALECT_VIOLATION", refusals.get(0).get("code").asText());
        assertEquals(outcome.get("reason").asText(), refusals.get(0).get("reason").asText());
        assertFalse(refusals.get(1).has("workflow"));
        assertEquals("VAL_BPMN_PARSE_FAILED", refusals.get(1).get("code").asText());
        assertTrue(refusals.get(1).get("reason").asText().contains("file 3"), refusals.get(1).toString());
        assertEquals("a", refusals.get(2).get("workflow").asText());
        assertEquals("VAL_UNIT_DUPLICATE_PROCESS", refusals.get(2).get("code").asText());
        assertTrue(refusals.get(2).get("reason").asText().contains("file 4"), refusals.get(2).toString());
        assertEquals("c", refusals.get(3).get("workflow").asText());
        assertEquals("VAL_UNIT_CALLEE_MISSING", refusals.get(3).get("code").asText());
        assertTrue(refusals.get(3).get("reason").asText().contains("missing"), refusals.get(3).toString());
        assertEquals(List.of(), WireContract.errors("Outcome", d.records().get(0).data()));
    }

    @Test
    void aCallForTheVersionLoadedTogetherFindsItsWorkflowInTheLoad() throws Exception {
        Decision d = load(Map.of(), deploymentCall("c", "d"), file("d"));
        assertEquals("carried out", d.result());
        assertEquals(List.of("rec.1.ver.c.1", "rec.1.ver.d.1", "rec.1.out.operator-1.7", "rec.1.head"), subjects(d));
    }

    @Test
    void aCallForTheVersionLoadedTogetherKeepsTheNumberTheLoadGivesTheCalledWorkflow() throws Exception {
        // The called workflow new in the load: its first number.
        Decision first = load(Map.of(), deploymentCall("c", "d"), file("d"));
        Version c = Version.read("rec.1.ver.c.1", first.records().get(0).data());
        assertNotNull(c);
        assertEquals(Step.call("Call", "d", Step.Binding.LOAD, 1L).to("End"), c.first());
        // The called workflow unchanged in the load: the number of its latest version, which the load reports.
        Version d3 = Version.read("rec.1.ver.d.3", relabel(load(Map.of(), file("d")).records().get(0).data(), 3));
        Decision again = load(Map.of("d", d3), deploymentCall("c", "d"), file("d"));
        assertEquals(List.of("rec.1.ver.c.1", "rec.1.out.operator-1.7", "rec.1.head"), subjects(again));
        assertEquals(Step.call("Call", "d", Step.Binding.LOAD, 3L).to("End"),
                Version.read("rec.1.ver.c.1", again.records().get(0).data()).first());
    }

    @Test
    void aCallsCopiesAreKeptInItsVersion() throws Exception {
        Decision d = load(Map.of(), call("c", "billing", "", "<camunda:in source=\"amount\" target=\"total\"/>"
                + "<camunda:out source=\"paid\" target=\"paid\"/>"));
        assertEquals(List.of(), WireContract.errors("Version", d.records().get(0).data()));
        assertEquals(Step.call("Call", "billing", Step.Binding.LATEST, null, List.of(new Step.Copy("amount", "total")),
                List.of(new Step.Copy("paid", "paid"))).to("End"), Version.read("rec.1.ver.c.1", d.records().get(0).data()).first());
    }

    @Test
    void aLoadWhoseVersionsWouldNotFitInOneAtomicWriteIsRefusedAndNothingChanges() throws Exception {
        // 998 new versions, the outcome and the head are the most one atomic batch holds.
        Decision fits = many(998);
        assertEquals("carried out", fits.result());
        assertEquals(Decision.BATCH_RECORDS, fits.records().size());
        JsonNode outcome = refusedOutcome(many(999), "VAL_PAYLOAD_TOO_LARGE");
        assertTrue(outcome.get("reason").asText().endsWith("; load fewer workflows at once"), outcome.toString());
    }

    /** A load of {@code count} new workflows, as the workflow reader would have read them. */
    private static Decision many(int count) {
        List<WorkflowReader.Read> read = new java.util.ArrayList<>();
        String[] texts = new String[count];
        for (int k = 0; k < count; k++) {
            read.add(new Workflow("w" + k, List.of(Step.end("End"))));
            texts[k] = "file " + k;
        }
        String body = files(texts);
        return Decide.of(1, 7, LOAD, bytes(body), HEAD, LIMITS, new Found(null, null, Map.of(), read), Steps.NONE);
    }

    @Test
    void eachWorkflowWhoseContentDiffersFromItsLatestVersionGetsTheNextNumber() throws Exception {
        // Three loads of changed content yield versions 1, 2 and 3.
        String one = file("a");
        String two = file("a", "check.credit");
        String three = file("a", "check.credit", "R5/PT30S");
        Decision first = load(Map.of(), one);
        assertEquals(List.of("rec.1.ver.a.1", "rec.1.out.operator-1.7", "rec.1.head"), subjects(first));
        assertVersions(first, "a", 1);
        Version v1 = Version.read("rec.1.ver.a.1", first.records().get(0).data());
        Decision second = load(Map.of("a", v1), two);
        assertEquals("rec.1.ver.a.2", second.records().get(0).subject());
        assertVersions(second, "a", 2);
        Version v2 = Version.read("rec.1.ver.a.2", second.records().get(0).data());
        Decision third = load(Map.of("a", v2), three);
        assertEquals("rec.1.ver.a.3", third.records().get(0).subject());
        assertVersions(third, "a", 3);
        JsonNode version = JSON.readTree(third.records().get(0).data());
        assertEquals(three, version.get("bpmn").asText());
        assertEquals(7, version.get("load").asLong());
        Version read = Version.read("rec.1.ver.a.3", third.records().get(0).data());
        assertNotNull(read);
        assertEquals(List.of(Step.task("Check", "check.credit", 5, Duration.ofSeconds(30)).to("End"), Step.end("End")), read.steps);
    }

    @Test
    void theLatestVersionsContentAgainMakesNoNewVersionAndReportsItsNumber() throws Exception {
        Version a = Version.read("rec.1.ver.a.4", relabel(load(Map.of(), file("a")).records().get(0).data(), 4));
        // One load: a unchanged keeps 4, b new gets 1.
        Decision d = load(Map.of("a", a), file("a"), file("b"));
        assertEquals(List.of("rec.1.ver.b.1", "rec.1.out.operator-1.7", "rec.1.head"), subjects(d));
        JsonNode versions = JSON.readTree(d.records().get(1).data()).get("versions");
        assertEquals("[{\"workflow\":\"a\",\"version\":4},{\"workflow\":\"b\",\"version\":1}]", versions.toString());
        // Only unchanged content: carried out, and nothing but the outcome and the head written.
        Decision same = load(Map.of("a", a), file("a"));
        assertEquals("carried out", same.result());
        assertEquals(List.of("rec.1.out.operator-1.7", "rec.1.head"), subjects(same));
    }

    @Test
    void aVersionOverTheLargestRecordIsRefusedAndNothingChanges() throws Exception {
        // A file the command limit takes, whose version record is over the largest record the broker takes.
        Decision.Limits narrow = Decision.Limits.of(8 * 1024, 512 * 1024, 2048, 255, 4 * 1024);
        String large = file("a").replace("<bpmn:startEvent id=\"Start\"/>", "<bpmn:startEvent id=\"Start\"><bpmn:"
                + "documentation>" + "x".repeat(4000) + "</bpmn:documentation></bpmn:startEvent>");
        String body = files(large);
        Needs needs = Decide.needs(1, LOAD, bytes(body), narrow);
        Decision d = Decide.of(1, 7, LOAD, bytes(body), HEAD, narrow, new Found(null, null, Map.of(), needs.files()),
                Steps.NONE);
        refusedOutcome(d, "VAL_PAYLOAD_TOO_LARGE");
    }

    @Test
    void aRefusalThatWouldBeOverTheLargestRecordRefusesTheLoadForItsSize() throws Exception {
        // Many small files the reader cannot read, each refused: their refusals together are over the largest record,
        // so the part could not write them.
        String[] small = new String[400];
        java.util.Arrays.fill(small, "x");
        Decision.Limits narrow = Decision.Limits.of(8 * 1024, 512 * 1024, 2048, 255, 16 * 1024);
        assertTrue(narrow.command() <= narrow.record(), "a command limit the engine starts with");
        String body = files(small);
        Needs needs = Decide.needs(1, LOAD, bytes(body), narrow);
        Decision d = Decide.of(1, 7, LOAD, bytes(body), HEAD, narrow, new Found(null, null, Map.of(), needs.files()),
                Steps.NONE);
        JsonNode outcome = refusedOutcome(d, "VAL_PAYLOAD_TOO_LARGE");
        assertFalse(outcome.has("refusals"), "the refusal names no workflow");
        assertTrue(outcome.get("reason").asText().endsWith("; load fewer files at once"), outcome.toString());
        for (Record r : d.records()) assertTrue(r.data().length <= narrow.record(), r.subject());
    }

    @Test
    void aLatestVersionNotInItsFormIsAnErrorTheEngineDidNotForesee() throws Exception {
        Map<String, Version> unreadable = new HashMap<>();
        unreadable.put("a", null);
        refusedOutcome(load(unreadable, file("a")), "SYS_FOLD_UNPROCESSABLE");
    }

    @Test
    void aLoadThatPassesItsChecksReadsTheLatestVersionOfEachOfItsWorkflows() {
        Needs needs = Decide.needs(1, LOAD, bytes(files(file("a"), file("b"))), LIMITS);
        assertEquals(List.of("a", "b"), needs.latest());
        assertEquals(2, needs.files().size());
        assertTrue(needs.files().get(0) instanceof Workflow);
    }

    @Test
    void theRecordsOfALoadAreInTheirForms() throws Exception {
        Decision d = load(Map.of(), file("a", "check.credit", "R2/PT1M"), deploymentCall("c", "a"), numberedCall("e"));
        assertEquals("carried out", d.result());
        for (int k = 0; k < 3; k++) {
            assertEquals(List.of(), WireContract.errors("Version", d.records().get(k).data()), d.records().get(k).subject());
        }
        assertEquals(List.of(), WireContract.errors("Outcome", d.records().get(3).data()));
        assertEquals(List.of(), WireContract.errors("Head", d.records().get(4).data()));
        Version e = Version.read("rec.1.ver.e.1", d.records().get(2).data());
        assertNotNull(e);
        assertEquals(Step.call("Call", "billing", Step.Binding.NUMBER, 2L).to("End"), e.first());
        assertEquals(Step.end("End"), e.after("Call"));
    }

    @Test
    void aVersionKeepsItsGatewaysItsParametersAndItsPathsAndIsReadBackAsTheyWere() throws Exception {
        List<Step> steps = List.of(
                Step.task("Check", "check", 3, Duration.ofSeconds(10)).with(List.of(new Step.Parameter("n", "${amount}"),
                        new Step.Parameter("none", "")), List.of(new Step.Parameter("total", "a text"))).to("Decide"),
                Step.gateway("Decide", List.of(new Step.Path("p1", "Check", "${total > 10}"), new Step.Path("p2", "Call",
                        "${ok}"), new Step.Path("p3", "End", null)), "p3"),
                Step.call("Call", "billing", Step.Binding.LATEST, null).to("Join"),
                Step.gateway("Join", List.of(new Step.Path("p4", "Other", null)), null), Step.end("End"), Step.end("Other"));
        byte[] record = Version.record(new Workflow("a", steps), 1, 7, "<file/>");
        assertEquals(List.of(), WireContract.errors("Version", record));
        Version read = Version.read("rec.1.ver.a.1", record);
        assertNotNull(read);
        assertEquals(steps, read.steps);
        assertEquals(steps.get(0), read.first());
        assertEquals(steps.get(1), read.after("Check"));
        // A record whose form leads to a step it does not hold, or has no end, or a gateway with no path, is no version.
        for (String[] change : new String[][]{{"\"to\":\"Other\"", "\"to\":\"Nowhere\""},
                {"\"next\":\"Join\"", "\"next\":\"Nowhere\""}, {"\"next\":\"Join\",", ""},
                {"\"default\":\"p3\"", "\"default\":\"p4\""}, {"\"condition\":\"${ok}\"", "\"condition\":7"},
                {"\"body\":\"a text\"", "\"body\":7"}, {"\"what\":\"END\"", "\"what\":\"STOP\""}}) {
            String text = new String(record, java.nio.charset.StandardCharsets.UTF_8);
            assertTrue(text.contains(change[0]), change[0] + " in " + text);
            assertEquals(null, Version.read("rec.1.ver.a.1", bytes(text.replace(change[0], change[1]))), change[0]);
        }
    }

    @Test
    void aVersionKeepsItsErrorEventsAndItsErrorEndEventsInItsForm() throws Exception {
        String file = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><bpmn:definitions xmlns:bpmn=\"" + BPMN + "\" "
                + "xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" id=\"definitions\" targetNamespace=\"urn:test\">"
                + "<bpmn:error id=\"refused\" errorCode=\"REFUSED\"/>"
                + "<bpmn:error id=\"lost\" errorCode=\"ORDER_LOST\" camunda:errorMessage=\"The order is lost\"/>"
                + "<bpmn:error id=\"gone\" errorCode=\"GONE\"/>"
                + "<bpmn:process id=\"a\" isExecutable=\"true\"><bpmn:startEvent id=\"Start\"/>"
                + "<bpmn:callActivity id=\"Ship\" calledElement=\"shipping\"/>"
                + "<bpmn:boundaryEvent id=\"Refused\" attachedToRef=\"Ship\"><bpmn:errorEventDefinition errorRef=\"refused\" "
                + "camunda:errorCodeVariable=\"refusal\" camunda:errorMessageVariable=\"refusalText\"/></bpmn:boundaryEvent>"
                + "<bpmn:boundaryEvent id=\"Any\" attachedToRef=\"Ship\"><bpmn:errorEventDefinition/></bpmn:boundaryEvent>"
                + "<bpmn:endEvent id=\"End\"/>"
                + "<bpmn:endEvent id=\"Lost\"><bpmn:errorEventDefinition errorRef=\"lost\"/></bpmn:endEvent>"
                + "<bpmn:endEvent id=\"Gone\"><bpmn:errorEventDefinition errorRef=\"gone\"/></bpmn:endEvent>"
                + "<bpmn:sequenceFlow id=\"f1\" sourceRef=\"Start\" targetRef=\"Ship\"/>"
                + "<bpmn:sequenceFlow id=\"f2\" sourceRef=\"Ship\" targetRef=\"End\"/>"
                + "<bpmn:sequenceFlow id=\"f3\" sourceRef=\"Refused\" targetRef=\"Lost\"/>"
                + "<bpmn:sequenceFlow id=\"f4\" sourceRef=\"Any\" targetRef=\"Gone\"/>"
                + "</bpmn:process></bpmn:definitions>";
        Decision d = load(Map.of(), file);
        assertEquals("carried out", d.result());
        byte[] record = d.records().get(0).data();
        assertEquals(List.of(), WireContract.errors("Version", record));
        JsonNode steps = JSON.readTree(record).get("steps");
        assertEquals("[{\"event\":\"Refused\",\"code\":\"REFUSED\",\"to\":\"Lost\",\"codeItem\":\"refusal\","
                + "\"detailItem\":\"refusalText\"},{\"event\":\"Any\",\"to\":\"Gone\"}]", steps.get(0).get("catches").toString());
        assertEquals("{\"step\":\"End\",\"what\":\"END\"}", steps.get(1).toString());
        assertEquals("{\"code\":\"ORDER_LOST\",\"detail\":\"The order is lost\"}", steps.get(2).get("error").toString());
        assertEquals("{\"code\":\"GONE\"}", steps.get(3).get("error").toString());
        Version read = Version.read("rec.1.ver.a.1", record);
        assertNotNull(read);
        assertEquals(List.of(new Step.Catch("Refused", "REFUSED", "Lost", "refusal", "refusalText"),
                new Step.Catch("Any", null, "Gone", null, null)), read.first().catches());
        assertEquals(new Step.EndError("ORDER_LOST", "The order is lost"), read.at("Lost").error());
    }

    @Test
    void aVersionKeepsItsTimerEventsAndDeadlinesInTheirForm() throws Exception {
        String file = "<bpmn:definitions xmlns:bpmn=\"http://www.omg.org/spec/BPMN/20100524/MODEL\" "
                + "xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" targetNamespace=\"urn:test\">"
                + "<bpmn:process id=\"a\" isExecutable=\"true\"><bpmn:startEvent id=\"Start\"/>"
                + "<bpmn:serviceTask id=\"Ship\" camunda:type=\"external\" camunda:topic=\"ship\"/>"
                + "<bpmn:boundaryEvent id=\"Late\" attachedToRef=\"Ship\"><bpmn:timerEventDefinition>"
                + "<bpmn:timeDuration> PT1H </bpmn:timeDuration></bpmn:timerEventDefinition></bpmn:boundaryEvent>"
                + "<bpmn:intermediateCatchEvent id=\"Pause\"><bpmn:timerEventDefinition><bpmn:timeDate>${due}</bpmn:timeDate>"
                + "</bpmn:timerEventDefinition></bpmn:intermediateCatchEvent><bpmn:endEvent id=\"End\"/>"
                + "<bpmn:sequenceFlow id=\"f1\" sourceRef=\"Start\" targetRef=\"Ship\"/>"
                + "<bpmn:sequenceFlow id=\"f2\" sourceRef=\"Ship\" targetRef=\"Pause\"/>"
                + "<bpmn:sequenceFlow id=\"f3\" sourceRef=\"Pause\" targetRef=\"End\"/>"
                + "<bpmn:sequenceFlow id=\"f4\" sourceRef=\"Late\" targetRef=\"End\"/>"
                + "</bpmn:process></bpmn:definitions>";
        Decision d = load(Map.of(), file);
        assertEquals("carried out", d.result());
        byte[] record = d.records().get(0).data();
        assertEquals(List.of(), WireContract.errors("Version", record));
        JsonNode steps = JSON.readTree(record).get("steps");
        assertEquals("[{\"event\":\"Late\",\"time\":{\"duration\":\"PT1H\"},\"to\":\"End\"}]",
                steps.get(0).get("deadlines").toString());
        assertEquals("{\"step\":\"Pause\",\"what\":\"TIMER\",\"next\":\"End\",\"time\":{\"date\":\"${due}\"}}",
                steps.get(1).toString());
        assertNotNull(Version.read("rec.1.ver.a.1", record));
    }

    // ---- loads ---------------------------------------------------------------------------------------------------

    /** A load of {@code files} decided as the part processor decides it, the latest versions being {@code latest}. */
    private static Decision load(Map<String, Version> latest, String... files) {
        String body = files(files);
        Needs needs = Decide.needs(1, LOAD, bytes(body), LIMITS);
        assertEquals(files.length, needs.files().size());
        return Decide.of(1, 7, LOAD, bytes(body), HEAD, LIMITS, new Found(null, null, latest, needs.files()), Steps.NONE);
    }

    private static List<String> subjects(Decision d) {
        return d.records().stream().map(Record::subject).toList();
    }

    private static void assertVersions(Decision d, String workflow, long version) throws Exception {
        JsonNode outcome = JSON.readTree(d.records().get(d.records().size() - 2).data());
        assertEquals("CARRIED_OUT", outcome.get("result").asText());
        assertEquals("[{\"workflow\":\"" + workflow + "\",\"version\":" + version + "}]", outcome.get("versions").toString());
    }

    /** The version record, as if the load had made it the version {@code number}. */
    private static byte[] relabel(byte[] record, long number) throws Exception {
        ObjectNode node = (ObjectNode) JSON.readTree(record);
        node.put("version", number);
        return JSON.writeValueAsBytes(node);
    }

    private static JsonNode refusedOutcome(Decision d, String code) throws Exception {
        assertEquals("refused", d.result());
        assertEquals(2, d.records().size(), "only the outcome and the head");
        JsonNode outcome = JSON.readTree(d.records().get(0).data());
        assertEquals("REFUSED", outcome.get("result").asText());
        assertEquals(code, outcome.get("code").asText(), outcome.toString());
        assertEquals(new Head("n1", 3L, 7), d.head());
        return outcome;
    }

    private static void refused(int part, String subject, String body, Decision.Limits limits, String code)
            throws Exception {
        Decision d = Decide.of(part, 7, subject, bytes(body), HEAD, limits,
                new Found(null, null, Map.of(), Decide.needs(part, subject, bytes(body), limits).files()), Steps.NONE);
        JsonNode outcome = refusedOutcome(d, code);
        assertFalse(outcome.has("refusals"), "the load's own failures name no workflow");
    }

    // ---- files ---------------------------------------------------------------------------------------------------

    private static String files(String... files) {
        ArrayNode list = JSON.createArrayNode();
        for (String file : files) list.add(file);
        return JSON.createObjectNode().set("files", list).toString();
    }

    private static String file(String workflow) {
        return file(workflow, "check");
    }

    private static String file(String workflow, String type) {
        return wrap(workflow, "<bpmn:serviceTask id=\"Check\" camunda:type=\"external\" camunda:topic=\"" + type + "\"/>");
    }

    private static String file(String workflow, String type, String cycle) {
        return wrap(workflow, "<bpmn:serviceTask id=\"Check\" camunda:type=\"external\" camunda:topic=\"" + type + "\">"
                + "<bpmn:extensionElements><camunda:failedJobRetryTimeCycle>" + cycle + "</camunda:failedJobRetryTimeCycle>"
                + "</bpmn:extensionElements></bpmn:serviceTask>");
    }

    private static String dialect(String workflow) {
        return wrap(workflow, "<bpmn:userTask id=\"Check\"/>");
    }

    private static String deploymentCall(String workflow, String called) {
        return call(workflow, called, " camunda:calledElementBinding=\"deployment\"");
    }

    private static String numberedCall(String workflow) {
        return call(workflow, "billing", " camunda:calledElementBinding=\"version\" camunda:calledElementVersion=\"2\"");
    }

    private static String call(String workflow, String called, String binding) {
        return call(workflow, called, binding, null);
    }

    /** A workflow file that calls {@code called}, with the call's {@code copies} when not null. */
    private static String call(String workflow, String called, String binding, String copies) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><bpmn:definitions xmlns:bpmn=\"" + BPMN + "\" "
                + "xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" id=\"definitions\" targetNamespace=\"urn:test\">"
                + "<bpmn:process id=\"" + workflow + "\" isExecutable=\"true\"><bpmn:startEvent id=\"Start\"/>"
                + "<bpmn:callActivity id=\"Call\" calledElement=\"" + called + "\"" + binding
                + (copies == null ? "/>" : "><bpmn:extensionElements>" + copies + "</bpmn:extensionElements>"
                + "</bpmn:callActivity>")
                + "<bpmn:endEvent id=\"End\"/>"
                + "<bpmn:sequenceFlow id=\"f1\" sourceRef=\"Start\" targetRef=\"Call\"/>"
                + "<bpmn:sequenceFlow id=\"f2\" sourceRef=\"Call\" targetRef=\"End\"/>"
                + "</bpmn:process></bpmn:definitions>";
    }

    /** A workflow file whose process runs {@code step}, a step with the id {@code Check}, between its start and end. */
    private static String wrap(String workflow, String step) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><bpmn:definitions xmlns:bpmn=\"" + BPMN + "\" "
                + "xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" id=\"definitions\" targetNamespace=\"urn:test\">"
                + "<bpmn:process id=\"" + workflow + "\" isExecutable=\"true\"><bpmn:startEvent id=\"Start\"/>" + step
                + "<bpmn:endEvent id=\"End\"/>"
                + "<bpmn:sequenceFlow id=\"f1\" sourceRef=\"Start\" targetRef=\"Check\"/>"
                + "<bpmn:sequenceFlow id=\"f2\" sourceRef=\"Check\" targetRef=\"End\"/>"
                + "</bpmn:process></bpmn:definitions>";
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
