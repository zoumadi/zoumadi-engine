// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.workflow;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The workflow reader reads a file: what the product runs into its form, what is read with no
 * effect ignored, and everything else refused, naming the element and what to change, the first check that fails in
 * the load's order giving the refusal.
 */
class WorkflowReaderTest {

    private static final String BPMN = "http://www.omg.org/spec/BPMN/20100524/MODEL";
    private static final String TEN_SECONDS = "PT10S";

    @Test
    void theRunListIsReadIntoItsFormTheFirstStepThenTheOthersInTheOrderOfTheFile() {
        // The steps and the flows stand in the file in another order than the paths'.
        String file = file("<bpmn:process id=\"orders.approval-v_2\" isExecutable=\"true\">"
                + "<bpmn:endEvent id=\"End\"/>"
                + task("Ship", "ship")
                + "<bpmn:callActivity id=\"Pay\" calledElement=\"billing.invoice\"/>"
                + "<bpmn:startEvent id=\"Start\"/>"
                + task("Check", "check.credit", "R5/PT30S")
                + flow("f3", "Pay", "Ship") + flow("f1", "Start", "Check") + flow("f4", "Ship", "End")
                + flow("f2", "Check", "Pay")
                + "</bpmn:process>");
        Workflow workflow = read(file);
        assertEquals("orders.approval-v_2", workflow.name());
        assertEquals(List.of(Step.task("Check", "check.credit", 5, Duration.ofSeconds(30)).to("Pay"), Step.end("End"),
                Step.task("Ship", "ship", 3, Duration.ofSeconds(10)).to("End"),
                Step.call("Pay", "billing.invoice", Step.Binding.LATEST, null).to("Ship")), workflow.steps());
    }

    @Test
    void aWorkflowOfOnlyAStartAndAnEndEventIsItsEnd() {
        assertEquals(List.of(Step.end("End")), read(workflow("w")).steps());
    }

    @Test
    void whatIsReadWithNoEffectIsIgnored() {
        // As the Camunda 7 Modeler draws it: layout, names, documentation, the file's declarations, the references to
        // the flows, the history time to live, the version tag and the asynchronous marks.
        String file = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<bpmn:definitions xmlns:bpmn=\"" + BPMN + "\" "
                + "xmlns:bpmndi=\"http://www.omg.org/spec/BPMN/20100524/DI\" "
                + "xmlns:dc=\"http://www.omg.org/spec/DD/20100524/DC\" "
                + "xmlns:di=\"http://www.omg.org/spec/DD/20100524/DI\" "
                + "xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" "
                + "xmlns:modeler=\"http://camunda.org/schema/modeler/1.0\" id=\"Definitions_1\" "
                + "targetNamespace=\"http://bpmn.io/schema/bpmn\" exporter=\"Camunda Modeler\" exporterVersion=\"5.31.0\" "
                + "modeler:executionPlatform=\"Camunda Platform\" modeler:executionPlatformVersion=\"7.22.0\">"
                + "<bpmn:process id=\"orders\" name=\"Orders\" isExecutable=\"true\" camunda:historyTimeToLive=\"180\" "
                + "camunda:versionTag=\"v1\">"
                + "<bpmn:documentation>Checks an order</bpmn:documentation>"
                + "<bpmn:startEvent id=\"Start\" name=\"Order in\" camunda:asyncAfter=\"true\">"
                + "<bpmn:outgoing>f1</bpmn:outgoing></bpmn:startEvent>"
                + "<bpmn:serviceTask id=\"Check\" name=\"Check credit\" camunda:asyncBefore=\"true\" "
                + "camunda:asyncAfter=\"true\" camunda:type=\"external\" camunda:topic=\"check.credit\">"
                + "<bpmn:documentation textFormat=\"text/plain\">Asks the bureau</bpmn:documentation>"
                + "<bpmn:incoming>f1</bpmn:incoming><bpmn:outgoing>f2</bpmn:outgoing></bpmn:serviceTask>"
                + "<bpmn:exclusiveGateway id=\"Good\" name=\"Good?\" camunda:asyncBefore=\"true\" default=\"f3\">"
                + "<bpmn:documentation>The bureau's answer</bpmn:documentation><bpmn:incoming>f2</bpmn:incoming>"
                + "<bpmn:outgoing>f3</bpmn:outgoing><bpmn:outgoing>f4</bpmn:outgoing></bpmn:exclusiveGateway>"
                + "<bpmn:endEvent id=\"End\" name=\"Done\" camunda:asyncBefore=\"true\">"
                + "<bpmn:incoming>f3</bpmn:incoming><bpmn:incoming>f4</bpmn:incoming></bpmn:endEvent>"
                + "<bpmn:sequenceFlow id=\"f1\" name=\"in\" sourceRef=\"Start\" targetRef=\"Check\"/>"
                + "<bpmn:sequenceFlow id=\"f2\" sourceRef=\"Check\" targetRef=\"Good\"/>"
                + "<bpmn:sequenceFlow id=\"f3\" name=\"yes\" sourceRef=\"Good\" targetRef=\"End\"/>"
                + "<bpmn:sequenceFlow id=\"f4\" name=\"no\" sourceRef=\"Good\" targetRef=\"End\">"
                + "<bpmn:documentation>Refused</bpmn:documentation><bpmn:conditionExpression "
                + "xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" xsi:type=\"bpmn:tFormalExpression\">${bad}"
                + "</bpmn:conditionExpression></bpmn:sequenceFlow>"
                + "</bpmn:process>"
                + "<bpmndi:BPMNDiagram id=\"Diagram_1\"><bpmndi:BPMNPlane id=\"Plane_1\" bpmnElement=\"orders\">"
                + "<bpmndi:BPMNShape id=\"Start_di\" bpmnElement=\"Start\"><dc:Bounds x=\"1\" y=\"2\" width=\"36\" "
                + "height=\"36\"/></bpmndi:BPMNShape>"
                + "<bpmndi:BPMNEdge id=\"f1_di\" bpmnElement=\"f1\"><di:waypoint x=\"37\" y=\"20\"/>"
                + "<di:waypoint x=\"90\" y=\"20\"/></bpmndi:BPMNEdge>"
                + "</bpmndi:BPMNPlane></bpmndi:BPMNDiagram>"
                + "</bpmn:definitions>";
        assertEquals(List.of(Step.task("Check", "check.credit", 3, Duration.ofSeconds(10)).to("Good"),
                Step.gateway("Good", List.of(new Step.Path("f3", "End", null), new Step.Path("f4", "End", "${bad}")), "f3"),
                Step.end("End")), read(file).steps());
    }

    @Test
    void aFileWithADocumentTypeDeclarationIsRefusedAndNothingOfItIsFetched() {
        String inner = file(process("w", "<bpmn:startEvent id=\"Start\"/><bpmn:endEvent id=\"End\"/>"
                + flow("f1", "Start", "End"))).substring("<?xml version=\"1.0\" encoding=\"UTF-8\"?>".length());
        for (String declaration : new String[] {"<!DOCTYPE definitions [<!ENTITY a \"aaaaaaaaaa\">]>",
                "<!DOCTYPE definitions [<!ENTITY outside SYSTEM \"file:///etc/passwd\">]>",
                "<!DOCTYPE definitions SYSTEM \"http://127.0.0.1:9/bpmn.dtd\">"}) {
            WorkflowReader.Refused refused = refused("<?xml version=\"1.0\"?>" + declaration + inner, 2,
                    "VAL_BPMN_PARSE_FAILED");
            assertNull(refused.workflow());
            assertTrue(refused.reason().contains("file 2"), refused.reason());
            assertTrue(refused.reason().contains("document type declaration"), refused.reason());
        }
    }

    @Test
    void aFileNestedAsDeepAsOneCommandHoldsIsRefusedWithoutReadingItsElementsAgainForEachOne() {
        // 140,000 elements, each inside the one before, as a load of a broker's largest message by default can hold.
        // Reading the elements again for each one took the square of their number, 38 seconds here; once, a fraction
        // of a second. The bound is wide, so that only the square passes it.
        StringBuilder file = new StringBuilder("<?xml version=\"1.0\"?><definitions xmlns=\"" + BPMN
                + "\" id=\"d\" targetNamespace=\"t\">");
        file.append("<a>".repeat(140_000)).append("</a>".repeat(140_000)).append("</definitions>");
        WorkflowReader.Refused refused = org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
                Duration.ofSeconds(10), () -> refused(file.toString(), 1, "VAL_BPMN_PARSE_FAILED"));
        assertNull(refused.workflow());
    }

    @Test
    void aFileTheModelLibraryCannotReadIsRefusedNamingItsPlaceInTheLoad() {
        for (String file : new String[] {"", "not xml", "<a/>", "<bpmn:definitions xmlns:bpmn=\"" + BPMN + "\">",
                // A flow the BPMN schema refuses: it names no step it leaves.
                file(process("w", "<bpmn:startEvent id=\"Start\"/><bpmn:endEvent id=\"End\"/>"
                        + "<bpmn:sequenceFlow id=\"f1\" targetRef=\"End\"/>"))}) {
            WorkflowReader.Refused refused = refused(file, 3, "VAL_BPMN_PARSE_FAILED");
            assertNull(refused.workflow());
            assertTrue(refused.reason().contains("file 3"), refused.reason());
        }
    }

    @Test
    void aProcessIdThatBreaksTheNameRuleIsRefusedBeforeTheFileIsReadAsBpmn() {
        // An id the BPMN schema takes, an id it does not, and ids the name rule refuses for their dots or length.
        for (String id : new String[] {"Sipariş", "orders approval", "a..b", ".a", "a".repeat(257)}) {
            WorkflowReader.Refused refused = refused(workflow(id), 1, "VAL_UNSAFE_PROCESS_ID");
            assertNull(refused.workflow());
            assertTrue(refused.reason().contains("file 1"), refused.reason());
        }
        assertEquals("a".repeat(256), read(workflow("a".repeat(256))).name());
    }

    @Test
    void anElementOutsideTheRunListIsRefusedNamingItAndWhatToChange() {
        String[][] cases = {
                // element in the file, the id or the name the reason names
                {workflow("w", "<bpmn:parallelGateway id=\"Decide\"/>"), "Decide"},
                {workflow("w", "<bpmn:inclusiveGateway id=\"Decide\"/>"), "Decide"},
                {workflow("w", "<bpmn:eventBasedGateway id=\"Decide\"/>"), "Decide"},
                {workflow("w", "<bpmn:exclusiveGateway id=\"Decide\"><bpmn:extensionElements>"
                        + "<camunda:executionListener class=\"a.B\" event=\"start\"/></bpmn:extensionElements>"
                        + "</bpmn:exclusiveGateway>"), "extensionElements"},
                {workflow("w", "<bpmn:userTask id=\"Approve\"/>"), "Approve"},
                {workflow("w", "<bpmn:scriptTask id=\"Script\"/>"), "Script"},
                {workflow("w", "<bpmn:intermediateThrowEvent id=\"Throw\"/>"), "Throw"},
                {file(process("w", "<bpmn:startEvent id=\"Start\"><bpmn:timerEventDefinition id=\"Timer\"/>"
                        + "</bpmn:startEvent><bpmn:endEvent id=\"End\"/>" + flow("f1", "Start", "End"))), "Start"},
                {file(process("w", "<bpmn:startEvent id=\"Start\"/><bpmn:endEvent id=\"End\">"
                        + "<bpmn:messageEventDefinition id=\"Message\"/></bpmn:endEvent>" + flow("f1", "Start", "End"))),
                        "End"},
                {file(process("w", "<bpmn:startEvent id=\"Start\"/><bpmn:endEvent id=\"End\"/>"
                        + "<bpmn:sequenceFlow id=\"f1\" sourceRef=\"Start\" targetRef=\"End\"><bpmn:conditionExpression "
                        + "xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" xsi:type=\"bpmn:tFormalExpression\">"
                        + "${ok}</bpmn:conditionExpression></bpmn:sequenceFlow>")), "f1"},
                {workflow("w", "<bpmn:serviceTask id=\"Check\" camunda:type=\"external\" camunda:topic=\"t\">"
                        + "<bpmn:extensionElements><camunda:executionListener class=\"a.B\" event=\"start\"/>"
                        + "</bpmn:extensionElements></bpmn:serviceTask>"), "camunda:executionListener"},
                {workflow("w", "<bpmn:callActivity id=\"Check\" calledElement=\"billing\">"
                        + "<bpmn:extensionElements><camunda:inputOutput><camunda:inputParameter name=\"a\">b"
                        + "</camunda:inputParameter></camunda:inputOutput></bpmn:extensionElements></bpmn:callActivity>"),
                        "camunda:inputOutput"},
                {workflow("w", "<bpmn:serviceTask id=\"Check\" camunda:class=\"a.B\"/>"), "Check"},
                {workflow("w", "<bpmn:serviceTask id=\"Check\"/>"), "Check"},
                {workflow("w", "<bpmn:serviceTask id=\"Check\" camunda:type=\"external\"/>"), "Check"},
                {workflow("w", "<bpmn:serviceTask id=\"Check\" camunda:type=\"external\" camunda:topic=\"t\" "
                        + "camunda:exclusive=\"false\"/>"), "camunda:exclusive"},
                {workflow("w", "<bpmn:serviceTask xmlns:x=\"urn:x\" id=\"Check\" camunda:type=\"external\" "
                        + "camunda:topic=\"t\" x:extra=\"1\"/>"), "Check"},
                {file("<bpmn:process id=\"w\" isExecutable=\"false\"><bpmn:startEvent id=\"Start\"/>"
                        + "<bpmn:endEvent id=\"End\"/>" + flow("f1", "Start", "End") + "</bpmn:process>"), "w"},
                {file("<bpmn:process id=\"w\"><bpmn:startEvent id=\"Start\"/>"
                        + "<bpmn:endEvent id=\"End\"/>" + flow("f1", "Start", "End") + "</bpmn:process>"), "w"},
                {file(process("w", "<bpmn:startEvent id=\"Start\"/><bpmn:endEvent id=\"End\"/>"
                        + flow("f1", "Start", "End")) + process("other", "<bpmn:startEvent id=\"S2\"/>"
                        + "<bpmn:endEvent id=\"E2\"/>" + flow("f2", "S2", "E2"))), "other"},
                {file(process("w", "<bpmn:startEvent id=\"Start\"/><bpmn:startEvent id=\"Again\"/>"
                        + "<bpmn:endEvent id=\"End\"/>" + flow("f1", "Start", "End") + flow("f2", "Again", "End"))),
                        "Again"},
                {file(process("w", "<bpmn:startEvent id=\"Start\"/><bpmn:endEvent id=\"End\"/>"
                        + "<bpmn:endEvent id=\"Also\"/>" + flow("f1", "Start", "End"))), "Also"},
                {file(process("w", "<bpmn:laneSet id=\"Lanes\"/><bpmn:startEvent id=\"Start\"/>"
                        + "<bpmn:endEvent id=\"End\"/>" + flow("f1", "Start", "End"))), "Lanes"},
                {file(process("w", "<bpmn:startEvent id=\"Start\"/><bpmn:endEvent id=\"End\"/>"
                        + flow("f1", "Start", "End") + "<bpmn:textAnnotation id=\"Note\"><bpmn:text>see</bpmn:text>"
                        + "</bpmn:textAnnotation>")), "Note"},
                {file(process("w", "<bpmn:extensionElements><camunda:properties><camunda:property name=\"a\" "
                        + "value=\"b\"/></camunda:properties></bpmn:extensionElements><bpmn:startEvent id=\"Start\"/>"
                        + "<bpmn:endEvent id=\"End\"/>" + flow("f1", "Start", "End"))), "w"},
                {"<?xml version=\"1.0\" encoding=\"UTF-8\"?><bpmn:definitions xmlns:bpmn=\"" + BPMN + "\" "
                        + "id=\"d\" targetNamespace=\"urn:test\"><bpmn:message id=\"Hello\"/>"
                        + process("w", "<bpmn:startEvent id=\"Start\"/><bpmn:endEvent id=\"End\"/>"
                        + flow("f1", "Start", "End")) + "</bpmn:definitions>", "Hello"},
        };
        for (String[] c : cases) {
            WorkflowReader.Refused refused = refused(c[0], 1, "VAL_BPMN_DIALECT_VIOLATION");
            assertTrue(refused.reason().contains(c[1]), refused.reason());
            assertTrue(refused.reason().contains(";"), "names what to change: " + refused.reason());
        }
    }

    @Test
    void aStepOrAPathOffTheWayFromTheStartToAnEndIsRefusedNamingIt() {
        String a = task("A", "a");
        String b = task("B", "b");
        String[][] cases = {
                // A branch from a task: A has two paths out.
                {file(process("w", "<bpmn:startEvent id=\"Start\"/>" + a + b + "<bpmn:endEvent id=\"End\"/>"
                        + flow("f1", "Start", "A") + flow("f2", "A", "B") + flow("f3", "A", "End")
                        + flow("f4", "B", "End"))), "f3"},
                // A step no path leads to, though it leads to the end.
                {file(process("w", "<bpmn:startEvent id=\"Start\"/>" + a + b + "<bpmn:endEvent id=\"End\"/>"
                        + flow("f1", "Start", "A") + flow("f2", "A", "End") + flow("f3", "B", "End"))), "serviceTask B"},
                // Two paths out of the start event.
                {file(process("w", "<bpmn:startEvent id=\"Start\"/>" + a + "<bpmn:endEvent id=\"End\"/>"
                        + flow("f1", "Start", "A") + flow("f2", "Start", "End") + flow("f3", "A", "End"))), "f2"},
                // A step reached that leads to no end.
                {file(process("w", "<bpmn:startEvent id=\"Start\"/>" + gateway("G", " default=\"f2\"") + a
                        + "<bpmn:endEvent id=\"End\"/>" + flow("f1", "Start", "G") + flow("f2", "G", "End")
                        + flow("f3", "G", "A", "${x}") + flow("f4", "A", "A"))), "serviceTask A"},
                // No step leads to the end: the first in the file after the start event is named.
                {file(process("w", "<bpmn:startEvent id=\"Start\"/>" + b + a + "<bpmn:endEvent id=\"End\"/>"
                        + flow("f1", "Start", "A") + flow("f2", "A", "B") + flow("f3", "B", "A"))), "serviceTask B"},
                // A loop no path leads to.
                {file(process("w", "<bpmn:startEvent id=\"Start\"/>" + a + b + "<bpmn:endEvent id=\"End\"/>"
                        + flow("f1", "Start", "End") + flow("f2", "A", "B") + flow("f3", "B", "A"))), "A"},
                // A step with no next step.
                {file(process("w", "<bpmn:startEvent id=\"Start\"/>" + a + "<bpmn:endEvent id=\"End\"/>"
                        + flow("f1", "Start", "A"))), "A"},
                // A flow leaving the end event, and one into the start event.
                {file(process("w", "<bpmn:startEvent id=\"Start\"/><bpmn:endEvent id=\"End\"/>"
                        + flow("f1", "Start", "End") + flow("f2", "End", "Start"))), "f2"},
                // A flow that does not join two steps.
                {file(process("w", "<bpmn:startEvent id=\"Start\"/><bpmn:endEvent id=\"End\"/>"
                        + flow("f1", "Start", "End") + flow("f2", "Start", "f1"))), "f2"},
                // No start event, and no end event.
                {file(process("w", a + "<bpmn:endEvent id=\"End\"/>" + flow("f1", "A", "End"))), "w"},
                {file(process("w", "<bpmn:startEvent id=\"Start\"/>" + a + flow("f1", "Start", "A"))), "w"},
        };
        for (String[] c : cases) {
            WorkflowReader.Refused refused = refused(c[0], 1, "VAL_BPMN_DIALECT_VIOLATION");
            assertTrue(refused.reason().contains(c[1]), refused.reason());
        }
        // A file that holds no process.
        refused("<?xml version=\"1.0\" encoding=\"UTF-8\"?><bpmn:definitions xmlns:bpmn=\"" + BPMN + "\" id=\"d\" "
                + "targetNamespace=\"urn:test\"/>", 1, "VAL_BPMN_DIALECT_VIOLATION");
    }

    @Test
    void aRetryCycleGivesTheTriesAndTheWaitOrTheProductsDefault() {
        assertEquals(Step.task("A", "a", 1, Duration.ZERO).to("End"), read(workflow("w", task("A", "a", "R1/PT0S"))).steps().get(0));
        assertEquals(Step.task("A", "a", 12, Duration.ofDays(1).plusMinutes(5)).to("End"),
                read(workflow("w", task("A", "a", "R12/P1DT5M"))).steps().get(0));
        assertEquals(Step.task("A", "a", 3, Duration.parse(TEN_SECONDS)).to("End"), read(workflow("w", task("A", "a"))).steps().get(0));
        // The duration in the spec's form only: no lower case, comma, sign or part below zero.
        for (String cycle : new String[] {"PT10S", "R0/PT10S", "R5/P1M", "R5/-PT1S", "R5/PT10S,PT20S", "R/PT10S", "",
                "R5", "R5/pt10s", "R5/PT1,5S", "R5/P1DT-1H", "R5/+PT10S"}) {
            WorkflowReader.Refused refused = refused(workflow("w", task("A", "a", cycle)), 1,
                    "VAL_BPMN_DIALECT_VIOLATION");
            assertTrue(refused.reason().contains("A"), refused.reason());
        }
        refused(workflow("w", "<bpmn:serviceTask id=\"A\" camunda:type=\"external\" camunda:topic=\"a\">"
                + "<bpmn:extensionElements><camunda:failedJobRetryTimeCycle>R1/PT1S</camunda:failedJobRetryTimeCycle>"
                + "<camunda:failedJobRetryTimeCycle>R2/PT1S</camunda:failedJobRetryTimeCycle></bpmn:extensionElements>"
                + "</bpmn:serviceTask>"), 1, "VAL_BPMN_DIALECT_VIOLATION");
    }

    @Test
    void aJobTypeTheProductKeepsOrThatBreaksTheRuleIsRefusedNamingIt() {
        WorkflowReader.Refused kept = refused(workflow("w", task("A", "_engine")), 1, "VAL_TOPIC_RESERVED");
        assertEquals("w", kept.workflow());
        assertTrue(kept.reason().contains("A") && kept.reason().contains("_engine"), kept.reason());
        for (String type : new String[] {"check credit", "a..b", "a.", "a.*", "a>", "x".repeat(257),
                new String(Character.toChars(0x1F600))}) {
            WorkflowReader.Refused refused = refused(workflow("w", task("A", type)), 1, "VAL_TOPIC_INVALID_GRAMMAR");
            assertTrue(refused.reason().contains("A"), refused.reason());
        }
        assertEquals("check/credit=2-ü", read(workflow("w", task("A", "check/credit=2-ü"))).steps().get(0).type());
    }

    @Test
    void anElementsChecksGoInDm6sOrderAndTheElementsInTheOrderOfTheFile() {
        // One element, two failing checks: the dialect's comes before the reserved job type's.
        refused(workflow("w", "<bpmn:serviceTask id=\"A\" camunda:type=\"external\" camunda:topic=\"_x\">"
                + "<bpmn:extensionElements><camunda:executionListener class=\"a.B\" event=\"start\"/>"
                + "</bpmn:extensionElements></bpmn:serviceTask>"), 1, "VAL_BPMN_DIALECT_VIOLATION");
        // Two elements: the first in the file gives the refusal.
        refused(file(process("w", "<bpmn:startEvent id=\"Start\"/>" + task("A", "_x")
                + "<bpmn:exclusiveGateway id=\"G\"/><bpmn:endEvent id=\"End\"/>" + flow("f1", "Start", "A")
                + flow("f2", "A", "G") + flow("f3", "G", "End"))), 1, "VAL_TOPIC_RESERVED");
        refused(file(process("w", "<bpmn:startEvent id=\"Start\"/><bpmn:parallelGateway id=\"G\"/>" + task("A", "_x")
                + "<bpmn:endEvent id=\"End\"/>" + flow("f1", "Start", "G") + flow("f2", "G", "A")
                + flow("f3", "A", "End"))), 1, "VAL_BPMN_DIALECT_VIOLATION");
        // An expression's refusal comes after the dialect's and before the job type's, of one element.
        String unread = "<camunda:inputOutput><camunda:inputParameter name=\"a\">${b.c}</camunda:inputParameter>"
                + "</camunda:inputOutput>";
        refused(workflow("w", task("A", "_x", null, unread)), 1, "VAL_EXPRESSION_UNSUPPORTED");
        refused(workflow("w", task("A", "a b", null, unread)), 1, "VAL_EXPRESSION_UNSUPPORTED");
        refused(workflow("w", task("A", "a", "R0/PT1S", unread)), 1, "VAL_BPMN_DIALECT_VIOLATION");
        // Every element before any path: a condition no one reads before the second path out of a task before it.
        refused(file(process("w", "<bpmn:startEvent id=\"Start\"/>" + task("A", "a") + gateway("G", "")
                + "<bpmn:endEvent id=\"End\"/>" + flow("f1", "Start", "A") + flow("f2", "A", "G") + flow("f3", "A", "End")
                + flow("f4", "G", "End", "${b.c}"))), 1, "VAL_EXPRESSION_UNSUPPORTED");
        // A job type that breaks both rules is the product's first.
        refused(workflow("w", task("A", "_a b")), 1, "VAL_TOPIC_RESERVED");
    }

    @Test
    void aCallIsReadWithTheVersionItAsksFor() {
        assertEquals(Step.call("C", "billing", Step.Binding.LATEST, null).to("End"), read(workflow("w", call("C", ""))).steps().get(0));
        assertEquals(Step.call("C", "billing", Step.Binding.LATEST, null).to("End"),
                read(workflow("w", call("C", " camunda:calledElementBinding=\"latest\""))).steps().get(0));
        assertEquals(Step.call("C", "billing", Step.Binding.NUMBER, 2L).to("End"), read(workflow("w", call("C",
                " camunda:calledElementBinding=\"version\" camunda:calledElementVersion=\"2\""))).steps().get(0));
        assertEquals(Step.call("C", "billing", Step.Binding.LOAD, null).to("End"),
                read(workflow("w", call("C", " camunda:calledElementBinding=\"deployment\""))).steps().get(0));
        // Data copied by name, in and out, each in the order of the file.
        assertEquals(Step.call("C", "billing", Step.Binding.LATEST, null,
                        List.of(new Step.Copy("amount", "total"), new Step.Copy("count", "n")),
                        List.of(new Step.Copy("paid", "paid"))).to("End"),
                read(workflow("w", "<bpmn:callActivity id=\"C\" calledElement=\"billing\"><bpmn:extensionElements>"
                        + "<camunda:in source=\"amount\" target=\"total\"/><camunda:out source=\"paid\" target=\"paid\"/>"
                        + "<camunda:in source=\"count\" target=\"n\"/>"
                        + "</bpmn:extensionElements></bpmn:callActivity>")).steps().get(0));
    }

    @Test
    void aCallTheProductCannotRunIsRefusedWithWhatToChange() {
        String[][] dialect = {
                {"<bpmn:callActivity id=\"C\" calledElement=\"billing\" camunda:calledElementBinding=\"versionTag\" "
                        + "camunda:calledElementVersionTag=\"v1\"/>", "C"},
                {"<bpmn:callActivity id=\"C\" calledElement=\"billing\" camunda:calledElementBinding=\"versionTag\"/>",
                        "tag"},
                {"<bpmn:callActivity id=\"C\" calledElement=\"billing\" camunda:calledElementBinding=\"version\"/>", "C"},
                {"<bpmn:callActivity id=\"C\" calledElement=\"billing\" camunda:calledElementBinding=\"version\" "
                        + "camunda:calledElementVersion=\"0\"/>", "C"},
                {"<bpmn:callActivity id=\"C\" calledElement=\"billing\" camunda:calledElementBinding=\"version\" "
                        + "camunda:calledElementVersion=\"two\"/>", "C"},
                {"<bpmn:callActivity id=\"C\" calledElement=\"billing\" camunda:calledElementVersion=\"2\"/>", "C"},
                {"<bpmn:callActivity id=\"C\"/>", "C"},
                {"<bpmn:callActivity id=\"C\" calledElement=\"billing\" camunda:calledElementTenantId=\"t\"/>", "C"},
                {inOut("<camunda:in sourceExpression=\"${a}\" target=\"b\"/>"), "expression"},
                {inOut("<camunda:in variables=\"all\"/>"), "all"},
                {inOut("<camunda:out variables=\"all\"/>"), "all"},
                {inOut("<camunda:in businessKey=\"${key}\"/>"), "C"},
                {inOut("<camunda:in source=\"a\" target=\"b\" local=\"true\"/>"), "C"},
                {inOut("<camunda:in source=\"a\"/>"), "C"},
                {inOut("<camunda:out source=\"a\" target=\"" + new String(Character.toChars(0x1F600)) + "\"/>"), "C"},
                {"<bpmn:callActivity id=\"C\" calledElement=\"billing\"><bpmn:multiInstanceLoopCharacteristics/>"
                        + "</bpmn:callActivity>", "C"},
        };
        for (String[] c : dialect) {
            WorkflowReader.Refused refused = refused(workflow("w", c[0]), 1, "VAL_BPMN_DIALECT_VIOLATION");
            assertTrue(refused.reason().contains(c[1]), refused.reason());
        }
        // A call that names its workflow by an expression, or by a name that breaks the name rule.
        for (String called : new String[] {"${callee}", "a b", "a..b"}) {
            WorkflowReader.Refused refused = refused(workflow("w", "<bpmn:callActivity id=\"C\" calledElement=\""
                    + called + "\"/>"), 1, "VAL_UNSAFE_PROCESS_ID");
            assertEquals("w", refused.workflow());
            assertTrue(refused.reason().contains("C"), refused.reason());
        }
    }

    @Test
    void aGatewayIsReadWithItsPathsInTheOrderOfTheFileTheirConditionsAndItsDefault() {
        // A gateway chooses, one joins, and a path leads back to an earlier task; the paths end at two end events.
        Workflow workflow = read(file(process("w", "<bpmn:startEvent id=\"Start\"/>" + gateway("Join", "")
                + task("Check", "check") + gateway("Approved", " name=\"Approved?\" default=\"toEnd\"")
                + task("Manual", "manual") + "<bpmn:endEvent id=\"End\"/><bpmn:endEvent id=\"Refused\"/>"
                + flow("f1", "Start", "Join") + flow("f2", "Join", "Check") + flow("f3", "Check", "Approved")
                + flow("toManual", "Approved", "Manual", "${amount > 1000}") + flow("toEnd", "Approved", "End")
                + flow("again", "Approved", "Join", "${again}") + flow("no", "Approved", "Refused", "${!ok}")
                + flow("f4", "Manual", "End"))));
        assertEquals(List.of(Step.gateway("Join", List.of(new Step.Path("f2", "Check", null)), null),
                Step.task("Check", "check", 3, Duration.ofSeconds(10)).to("Approved"),
                Step.gateway("Approved", List.of(new Step.Path("toManual", "Manual", "${amount > 1000}"),
                        new Step.Path("toEnd", "End", null), new Step.Path("again", "Join", "${again}"),
                        new Step.Path("no", "Refused", "${!ok}")), "toEnd"),
                Step.task("Manual", "manual", 3, Duration.ofSeconds(10)).to("End"), Step.end("End"),
                Step.end("Refused")), workflow.steps());
    }

    @Test
    void aGatewaysPathsAreReadAsCamunda8ReadsThem() {
        // One path out needs no condition and may have one; a default's condition is read and kept.
        assertEquals(Step.gateway("G", List.of(new Step.Path("f2", "End", "${x}")), null),
                read(branch("", flow("f2", "G", "End", "${x}"))).steps().get(0));
        assertEquals(Step.gateway("G", List.of(new Step.Path("f2", "End", "${x}"), new Step.Path("f3", "A", "${y}")), "f3"),
                read(branch(" default=\"f3\"", flow("f2", "G", "End", "${x}") + flow("f3", "G", "A", "${y}")
                        + flow("f4", "A", "End"))).steps().get(0));
        // Of more than one, each has a condition but the default.
        dialect(branch("", flow("f2", "G", "End") + flow("f3", "G", "A", "${y}") + flow("f4", "A", "End")), "f2");
        dialect(branch(" default=\"f2\"", flow("f2", "G", "End") + flow("f3", "G", "A") + flow("f4", "A", "End")), "f3");
        // A default that is no path out of its gateway.
        dialect(branch(" default=\"f4\"", flow("f2", "G", "End", "${x}") + flow("f3", "G", "A", "${y}")
                + flow("f4", "A", "End")), "exclusiveGateway G");
        // A path out of a gateway with no id, and a condition that holds an element.
        dialect(branch("", flow("f2", "G", "End").replace(" id=\"f2\"", "")), "exclusiveGateway G");
        dialect(branch("", flow("f2", "G", "End", "<![CDATA[${x}]]><bpmn:documentation>a</bpmn:documentation>")), "f2");
        // A condition on a path that leaves a task.
        dialect(branch("", flow("f2", "G", "A") + flow("f4", "A", "End", "${x}")), "f4");
    }

    @Test
    void aConditionIsReadWithoutTheSpaceAroundItAsCamunda7ReadsIt() {
        assertEquals("${x}", read(branch("", flow("f2", "G", "End", "\n    ${x}\n  "))).steps().get(0).paths().get(0)
                .condition());
        assertEquals("${a < b}", read(branch("", flow("f2", "G", "End", "<![CDATA[${a < b}]]>"))).steps().get(0).paths()
                .get(0).condition());
    }

    @Test
    void aLoopOfGatewaysOnlyIsRefusedNamingItsFirstGatewayInTheFile() {
        String loop = "<bpmn:startEvent id=\"Start\"/>" + gateway("Before", "") + gateway("Second", " default=\"f4\"")
                + gateway("First", "") + "<bpmn:endEvent id=\"End\"/>" + flow("f1", "Start", "Before")
                + flow("f2", "Before", "First") + flow("f3", "First", "Second") + flow("f4", "Second", "End");
        read(file(process("w", loop)));
        dialect(file(process("w", loop + flow("f5", "Second", "First", "${x}"))), "exclusiveGateway Second");
        dialect(branch(" default=\"f2\"", flow("f2", "G", "End") + flow("f3", "G", "G", "${x}")), "exclusiveGateway G");
        // A loop with a task in it is a workflow's own, and is read.
        read(branch(" default=\"f2\"", flow("f2", "G", "End") + flow("f3", "G", "A", "${x}") + flow("f4", "A", "G")));
    }

    @Test
    void aFileOfManyGatewaysIsReadInTimeWithItsSize() {
        // As many gateways in a row as a load holds, each with a path to the end, in the file's order and against it.
        StringBuilder steps = new StringBuilder();
        StringBuilder flows = new StringBuilder(flow("in", "Start", "G0"));
        int count = 5_000;
        for (int k = count - 1; k >= 0; k--) {
            steps.append(gateway("G" + k, " default=\"d" + k + "\""));
            flows.append(flow("d" + k, "G" + k, "End"));
            if (k > 0) flows.append(flow("f" + k, "G" + (k - 1), "G" + k, "${x}"));
        }
        String file = file(process("w", "<bpmn:startEvent id=\"Start\"/>" + steps + "<bpmn:endEvent id=\"End\"/>" + flows));
        assertEquals(count + 1, org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(20),
                () -> read(file)).steps().size());
    }

    @Test
    void aServiceTasksParametersAreReadInTheOrderOfTheFile() {
        Step task = read(workflow("w", task("A", "a", "R5/PT1S", "<camunda:inputOutput>"
                + "<camunda:inputParameter name=\"text\">a text</camunda:inputParameter>"
                + "<camunda:outputParameter name=\"total\">${sum}</camunda:outputParameter>"
                + "<camunda:inputParameter name=\"none\"/>"
                + "<camunda:inputParameter name=\"big\"><![CDATA[${amount > 10 && ok}]]></camunda:inputParameter>"
                + "<camunda:inputParameter name=\"text\">\n  ${other}\n</camunda:inputParameter>"
                + "<camunda:inputParameter name=\"blank\">  </camunda:inputParameter></camunda:inputOutput>"))).steps().get(0);
        // The space around a body is not the body's, as Camunda 7 reads it; one of only space is empty.
        assertEquals(Step.task("A", "a", 5, Duration.ofSeconds(1)).with(List.of(new Step.Parameter("text", "a text"),
                new Step.Parameter("none", ""), new Step.Parameter("big", "${amount > 10 && ok}"),
                new Step.Parameter("text", "${other}"), new Step.Parameter("blank", "")),
                List.of(new Step.Parameter("total", "${sum}"))).to("End"), task);
        for (String broken : new String[]{"<camunda:inputParameter>a</camunda:inputParameter>",
                "<camunda:inputParameter name=\"\">a</camunda:inputParameter>",
                // A line's end or another control character, which a character reference brings into a name.
                "<camunda:inputParameter name=\"a&#10;b\">a</camunda:inputParameter>",
                "<camunda:outputParameter name=\"a&#x85;b\">a</camunda:outputParameter>",
                "<camunda:outputParameter name=\"" + new String(Character.toChars(0x1F600)) + "\">a</camunda:outputParameter>",
                "<camunda:inputParameter name=\"a\" other=\"b\">a</camunda:inputParameter>",
                "<camunda:properties/>"}) {
            dialect(workflow("w", task("A", "a", null, "<camunda:inputOutput>" + broken + "</camunda:inputOutput>")),
                    "serviceTask A");
        }
        dialect(workflow("w", task("A", "a", null, "<camunda:inputOutput/><camunda:inputOutput/>")), "serviceTask A");
    }

    @Test
    void anExpressionOutsideTheLanguageIsRefusedNamingItsElementAndNeverItself() {
        for (String text : new String[]{"${secret.part}", "#{secret}", "secret ${x}", "secret", "${secret", "${secret()}",
                "${secret + 1}", "${secret ? 1 : 2}", "${" + "!".repeat(65) + "secret}", ""}) {
            WorkflowReader.Refused refused = refused(branch("", flow("f2", "G", "End", text)), 1, "VAL_EXPRESSION_UNSUPPORTED");
            assertTrue(refused.reason().contains("sequenceFlow f2") && refused.reason().contains(";"), refused.reason());
            assertTrue(!refused.reason().contains("secret"), refused.reason());
        }
        for (String attribute : new String[]{"language=\"groovy\"", "camunda:resource=\"deployment://a.groovy\""}) {
            String condition = flow("f2", "G", "End", "${x}").replace("<bpmn:conditionExpression ",
                    "<bpmn:conditionExpression " + attribute + " ");
            assertTrue(refused(branch("", condition), 1, "VAL_EXPRESSION_UNSUPPORTED").reason().contains("sequenceFlow f2"));
        }
        for (String body : new String[]{"${secret.part}", "secret ${x}", "#{secret}", "<camunda:list/>",
                "<camunda:map><camunda:entry key=\"secret\">1</camunda:entry></camunda:map>",
                "<camunda:script scriptFormat=\"groovy\">secret</camunda:script>"}) {
            for (String kind : new String[]{"inputParameter", "outputParameter"}) {
                WorkflowReader.Refused refused = refused(workflow("w", task("A", "a", null, "<camunda:inputOutput><camunda:"
                        + kind + " name=\"total\">" + body + "</camunda:" + kind + "></camunda:inputOutput>")), 1,
                        "VAL_EXPRESSION_UNSUPPORTED");
                assertTrue(refused.reason().contains("camunda:" + kind + " total of serviceTask A")
                        && refused.reason().contains(";"), refused.reason());
                assertTrue(!refused.reason().contains("secret"), refused.reason());
            }
        }
    }

    // ---- files ---------------------------------------------------------------------------------------------------

    private static Workflow read(String file) {
        WorkflowReader.Read read = WorkflowReader.read(file, 1);
        return assertInstanceOf(Workflow.class, read, String.valueOf(read));
    }

    private static WorkflowReader.Refused refused(String file, int place, String code) {
        WorkflowReader.Refused refused = assertInstanceOf(WorkflowReader.Refused.class, WorkflowReader.read(file, place),
                file);
        assertEquals(code, refused.code(), refused.reason());
        assertTrue(!refused.reason().isEmpty());
        return refused;
    }

    private static String file(String processes) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><bpmn:definitions xmlns:bpmn=\"" + BPMN + "\" "
                + "xmlns:camunda=\"http://camunda.org/schema/1.0/bpmn\" id=\"d\" targetNamespace=\"urn:test\">"
                + processes + "</bpmn:definitions>";
    }

    private static String process(String id, String body) {
        return "<bpmn:process id=\"" + id + "\" isExecutable=\"true\">" + body + "</bpmn:process>";
    }

    /** A file whose process {@code id} runs {@code steps} in a line between a start event and an end event. */
    private static String workflow(String id, String... steps) {
        StringBuilder body = new StringBuilder("<bpmn:startEvent id=\"Start\"/>");
        List<String> ids = new ArrayList<>(List.of("Start"));
        Pattern idOf = Pattern.compile("id=\"([^\"]+)\"");
        for (String step : steps) {
            body.append(step);
            Matcher m = idOf.matcher(step);
            if (!m.find()) throw new IllegalArgumentException(step);
            ids.add(m.group(1));
        }
        body.append("<bpmn:endEvent id=\"End\"/>");
        ids.add("End");
        for (int k = 1; k < ids.size(); k++) body.append(flow("f" + k, ids.get(k - 1), ids.get(k)));
        return file(process(id, body.toString()));
    }

    private static String task(String id, String type) {
        return "<bpmn:serviceTask id=\"" + id + "\" camunda:type=\"external\" camunda:topic=\"" + type + "\"/>";
    }

    private static String task(String id, String type, String cycle) {
        return "<bpmn:serviceTask id=\"" + id + "\" camunda:type=\"external\" camunda:topic=\"" + type + "\">"
                + "<bpmn:extensionElements><camunda:failedJobRetryTimeCycle>" + cycle
                + "</camunda:failedJobRetryTimeCycle></bpmn:extensionElements></bpmn:serviceTask>";
    }

    /** A service task with a retry cycle when {@code cycle} is not null, and with {@code extensions}. */
    private static String task(String id, String type, String cycle, String extensions) {
        return "<bpmn:serviceTask id=\"" + id + "\" camunda:type=\"external\" camunda:topic=\"" + type + "\">"
                + "<bpmn:extensionElements>" + extensions + (cycle == null ? "" : "<camunda:failedJobRetryTimeCycle>"
                + cycle + "</camunda:failedJobRetryTimeCycle>") + "</bpmn:extensionElements></bpmn:serviceTask>";
    }

    private static String gateway(String id, String attributes) {
        return "<bpmn:exclusiveGateway id=\"" + id + "\"" + attributes + "/>";
    }

    /** A file whose start leads to the gateway {@code G}; it holds a task {@code A} when a flow names it. */
    private static String branch(String gateway, String flows) {
        return file(process("w", "<bpmn:startEvent id=\"Start\"/>" + gateway("G", gateway)
                + (flows.contains("\"A\"") ? task("A", "a") : "") + "<bpmn:endEvent id=\"End\"/>" + flow("f1", "Start", "G")
                + flows));
    }

    private static String flow(String id, String from, String to, String condition) {
        return "<bpmn:sequenceFlow id=\"" + id + "\" sourceRef=\"" + from + "\" targetRef=\"" + to + "\">"
                + "<bpmn:conditionExpression xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" "
                + "xsi:type=\"bpmn:tFormalExpression\">" + (condition.startsWith("<![CDATA[") ? condition
                : condition.replace("&", "&amp;").replace("<", "&lt;")) + "</bpmn:conditionExpression></bpmn:sequenceFlow>";
    }

    private static void dialect(String file, String names) {
        WorkflowReader.Refused refused = refused(file, 1, "VAL_BPMN_DIALECT_VIOLATION");
        assertTrue(refused.reason().contains(names) && refused.reason().contains(";"), refused.reason());
    }

    private static String call(String id, String attributes) {
        return "<bpmn:callActivity id=\"" + id + "\" calledElement=\"billing\"" + attributes + "/>";
    }

    private static String inOut(String mapping) {
        return "<bpmn:callActivity id=\"C\" calledElement=\"billing\"><bpmn:extensionElements>" + mapping
                + "</bpmn:extensionElements></bpmn:callActivity>";
    }

    private static String flow(String id, String from, String to) {
        return "<bpmn:sequenceFlow id=\"" + id + "\" sourceRef=\"" + from + "\" targetRef=\"" + to + "\"/>";
    }
}
