// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.workflow;

import org.cibseven.bpm.model.bpmn.Bpmn;
import org.w3c.dom.Attr;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXParseException;
import org.xml.sax.helpers.DefaultHandler;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The workflow reader. It reads one file of a load
 * with CIBSeven's model library and gives the file's workflow in its form, or the first check the file
 * fails, in the load's order: over the file's elements in the order they stand in it, each element's checks in the order
 * of the codes {@code VAL_UNSAFE_PROCESS_ID}, {@code VAL_BPMN_PARSE_FAILED}, {@code VAL_BPMN_DIALECT_VIOLATION},
 * {@code VAL_TOPIC_RESERVED}, {@code VAL_TOPIC_INVALID_GRAMMAR}; then the line its steps stand in. It reads only the
 * file it is given: never the broker, and never another file.
 */
public final class WorkflowReader {

    /** What the reader gives for a file: its workflow, or why the file is refused. */
    public sealed interface Read permits Workflow, Refused {
    }

    /**
     * Why a file is refused: the first check it fails, in the load's order.
     *
     * @param workflow the workflow refused, or null when the file names none by the name rule
     */
    public record Refused(String workflow, String code, String reason) implements Read {
    }

    static final String UNSAFE = "VAL_UNSAFE_PROCESS_ID";
    static final String PARSE = "VAL_BPMN_PARSE_FAILED";
    static final String DIALECT = "VAL_BPMN_DIALECT_VIOLATION";
    static final String RESERVED = "VAL_TOPIC_RESERVED";
    static final String GRAMMAR = "VAL_TOPIC_INVALID_GRAMMAR";

    /** The tries and the wait of a service task that gives no retry cycle. */
    static final int TRIES = 3;
    static final Duration WAIT = Duration.ofSeconds(10);

    private static final String BPMN = "http://www.omg.org/spec/BPMN/20100524/MODEL";
    private static final String BPMNDI = "http://www.omg.org/spec/BPMN/20100524/DI";
    private static final String CAMUNDA = "http://camunda.org/schema/1.0/bpmn";
    private static final String MODELER = "http://camunda.org/schema/modeler/1.0";

    /** A workflow's name: segments of letters, digits and {@code - _ / =} joined by single dots, at most {@link #NAME} characters. */
    private static final Pattern WORKFLOW = Pattern.compile("[A-Za-z0-9_/=-]+(\\.[A-Za-z0-9_/=-]+)*");
    private static final int NAME = 256;
    /** A character of a job type's segment, as {@code api/asyncapi.yaml} gives it. */
    private static final String TYPE_CHARACTER = "[\\x{21}-\\x{29}\\x{2B}-\\x{2D}\\x{2F}-\\x{3D}\\x{3F}-\\x{7E}"
            + "\\x{A1}-\\x{167F}\\x{1681}-\\x{1FFF}\\x{200B}-\\x{2027}\\x{202A}-\\x{202E}\\x{2030}-\\x{205E}"
            + "\\x{2060}-\\x{2FFF}\\x{3001}-\\x{D7FF}\\x{E000}-\\x{FFFF}]";
    /** A job type: segments joined by single dots, at most {@link #NAME} characters; one beginning with {@code _} is kept. */
    private static final Pattern TYPE = Pattern.compile(TYPE_CHARACTER + "+(\\." + TYPE_CHARACTER + "+)*");
    /** A data name: at least one character, none a control character or outside the Basic Multilingual Plane. */
    private static final Pattern ITEM = Pattern.compile("[\\x{20}-\\x{7E}\\x{A0}-\\x{D7FF}\\x{E000}-\\x{FFFF}]+");
    /** A duration of days, hours, minutes and seconds, as {@code api/asyncapi.yaml} gives it. */
    private static final String DURATION = "P(?!$)([0-9]+D)?(T(?=[0-9])([0-9]+H)?([0-9]+M)?([0-9]+(\\.[0-9]+)?S)?)?";
    /** A retry cycle: {@code R<n>/<duration>}, n at least 1. */
    private static final Pattern CYCLE = Pattern.compile("R([1-9][0-9]{0,8})/(" + DURATION + ")");
    private static final Pattern NUMBER = Pattern.compile("[1-9][0-9]{0,17}");
    /** How the model library's XML errors give their line. */
    private static final Pattern LINE = Pattern.compile("Line=([0-9]+)");

    private static final String NAME_RULE = "1 to 256 of the letters A-Z and a-z, digits and - _ / =, in segments "
            + "joined by single dots";
    private static final String TYPE_RULE = "1 to 256 characters with no whitespace, control character, *, > or "
            + "character outside the Basic Multilingual Plane, in segments joined by single dots, none empty";

    private WorkflowReader() {
    }

    /**
     * Reads one file of a load.
     *
     * @param file  the file as the load carries it
     * @param place its place in the load, from 1, which a reason names when the file names no workflow
     */
    public static Read read(String file, int place) {
        byte[] bytes = file.getBytes(StandardCharsets.UTF_8);
        Document document;
        try {
            document = (Document) Bpmn.readModelFromStream(new ByteArrayInputStream(bytes)).getDocument()
                    .getDomSource().getNode();
        } catch (RuntimeException e) {
            return unread(file, bytes, place, e);
        }
        Walk walk = new Walk(place, document);
        try {
            return walk.workflow(document.getDocumentElement());
        } catch (Refusal refusal) {
            return refusal.refused;
        }
    }

    /**
     * A file the model library does not read. A document type declaration is never read further; otherwise a process
     * id or a called workflow's name that breaks the name rule comes before the parse, found by a plain read
     * of the XML, which also takes no document type declaration and no outside entity.
     */
    private static Read unread(String file, byte[] bytes, int place, RuntimeException e) {
        if (file.contains("<!DOCTYPE")) {
            return new Refused(null, PARSE, inFile(place) + " holds a document type declaration, which the product does "
                    + "not read; remove it");
        }
        Document plain = plain(bytes);
        if (plain != null) {
            String workflow = null;
            NodeList elements = plain.getElementsByTagNameNS(BPMN, "*");
            // The list's length walks up from its last element each time it is asked: asked once, a file nested deep
            // is read in time with its size, not its square.
            int count = elements.getLength();
            for (int k = 0; k < count; k++) {
                Element element = (Element) elements.item(k);
                if (is(element, BPMN, "process")) {
                    if (!name(element.getAttribute("id"))) {
                        return new Refused(null, UNSAFE, processId(element.getAttribute("id"), place));
                    }
                    if (workflow == null) workflow = element.getAttribute("id");
                } else if (is(element, BPMN, "callActivity") && element.hasAttribute("calledElement")
                        && !name(element.getAttribute("calledElement"))) {
                    return new Refused(workflow, UNSAFE, called(element.getAttribute("id"), workflow, place));
                }
            }
        }
        return new Refused(null, PARSE, inFile(place) + " is not BPMN 2.0 the model library reads" + at(e)
                + "; correct the file");
    }

    /** The file as XML alone, with secure processing and no document type declaration; null when it is not XML. */
    private static Document plain(byte[] bytes) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            builder.setErrorHandler(new DefaultHandler());
            return builder.parse(new ByteArrayInputStream(bytes));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The line of the file where the XML reader stopped, when it says: the model library gives it in its message, which
     * a reason does not repeat, since it may quote the file.
     */
    private static String at(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof SAXParseException p && p.getLineNumber() > 0) return " at line " + p.getLineNumber();
            Matcher line = t.getMessage() == null ? null : LINE.matcher(t.getMessage());
            if (line != null && line.find()) return " at line " + line.group(1);
        }
        return "";
    }

    private static boolean name(String name) {
        return name.length() <= NAME && WORKFLOW.matcher(name).matches();
    }

    private static String inFile(int place) {
        return "The load's file " + place;
    }

    private static String processId(String id, int place) {
        return "The process id '" + id + "' of the load's file " + place + " breaks the name rule; use " + NAME_RULE;
    }

    private static String called(String call, String workflow, int place) {
        return "The callActivity " + call + (workflow == null ? " of the load's file " + place : " of workflow " + workflow)
                + " names the workflow it starts by an expression or by a name that breaks the name rule; name it by "
                + "its process id, " + NAME_RULE;
    }

    private static boolean is(Element element, String namespace, String local) {
        return namespace.equals(element.getNamespaceURI()) && local.equals(element.getLocalName());
    }

    private static List<Element> children(Element element) {
        List<Element> children = new ArrayList<>();
        for (Node n = element.getFirstChild(); n != null; n = n.getNextSibling()) {
            if (n instanceof Element child) children.add(child);
        }
        return children;
    }

    /** An element as a reason names it: a BPMN element by its kind and id, an extension by its Camunda name. */
    private static String named(Element element) {
        String id = element.getAttribute("id");
        String kind = BPMN.equals(element.getNamespaceURI()) ? element.getLocalName()
                : CAMUNDA.equals(element.getNamespaceURI()) ? "camunda:" + element.getLocalName() : element.getNodeName();
        return id.isEmpty() ? kind : kind + " " + id;
    }

    /** The first check a file fails: the walk stops at it. */
    private static final class Refusal extends Exception {

        final transient Refused refused;

        Refusal(String workflow, String code, String reason) {
            super(reason, null, false, false);
            this.refused = new Refused(workflow, code, reason);
        }
    }

    /** One walk over a file the model library read, in the order its elements stand in it. */
    private static final class Walk {

        private final int place;
        /** The workflow the file names, once its process id is known to keep the name rule. */
        private String workflow;
        private Element process;
        private String start;
        private String end;
        private final Map<String, Element> steps = new LinkedHashMap<>();
        private final List<Element> flows = new ArrayList<>();
        private final Map<String, Step> formed = new HashMap<>();
        private final Map<String, Element> cycles = new HashMap<>();
        private final Map<String, List<Step.Copy>> ins = new HashMap<>();
        private final Map<String, List<Step.Copy>> outs = new HashMap<>();

        Walk(int place, Document document) {
            this.place = place;
            // A refusal names the workflow the file's process names, also for an element before it.
            NodeList processes = document.getElementsByTagNameNS(BPMN, "process");
            if (processes.getLength() > 0 && name(((Element) processes.item(0)).getAttribute("id"))) {
                workflow = ((Element) processes.item(0)).getAttribute("id");
            }
        }

        Read workflow(Element definitions) throws Refusal {
            attributes(definitions, Set.of("id", "name", "targetNamespace", "exporter", "exporterVersion"), Set.of(),
                    "the definitions");
            for (Element child : children(definitions)) {
                if (is(child, BPMNDI, "BPMNDiagram")) continue;
                if (is(child, BPMN, "process")) process(child);
                else throw outside(child, null);
            }
            if (process == null) {
                throw new Refusal(null, DIALECT, inFile(place) + " holds no process; a workflow file holds one "
                        + "executable process");
            }
            return new Workflow(workflow, form(line()));
        }

        private void process(Element element) throws Refusal {
            String id = element.getAttribute("id");
            if (!name(id)) throw new Refusal(null, UNSAFE, processId(id, place));
            if (process != null) {
                throw new Refusal(workflow, DIALECT, "The load's file " + place + " holds a second process, " + id
                        + "; load each workflow in a file of its own");
            }
            process = element;
            workflow = id;
            attributes(element, Set.of("id", "name", "isExecutable"), Set.of("historyTimeToLive", "versionTag"),
                    "process " + id);
            if (!"true".equals(element.getAttribute("isExecutable"))) {
                throw new Refusal(workflow, DIALECT, "The process " + id + " is not marked executable; set isExecutable "
                        + "to true");
            }
            for (Element child : children(element)) {
                if (is(child, BPMN, "documentation")) continue;
                if (is(child, BPMN, "startEvent") || is(child, BPMN, "endEvent") || is(child, BPMN, "serviceTask")
                        || is(child, BPMN, "callActivity")) {
                    step(child);
                } else if (is(child, BPMN, "sequenceFlow")) {
                    flow(child);
                } else {
                    throw outside(child, null);
                }
            }
        }

        /** A step's checks: its called workflow's name, then what it holds, then what it is, then its job type. */
        private void step(Element element) throws Refusal {
            String id = element.getAttribute("id");
            String kind = element.getLocalName();
            if (kind.equals("callActivity") && element.hasAttribute("calledElement")
                    && !name(element.getAttribute("calledElement"))) {
                throw new Refusal(workflow, UNSAFE, called(id, workflow, place));
            }
            String where = named(element) + of();
            attributes(element, kind.equals("callActivity") ? Set.of("id", "name", "calledElement") : Set.of("id", "name"),
                    switch (kind) {
                        case "serviceTask" -> Set.of("asyncBefore", "asyncAfter", "type", "topic");
                        case "callActivity" -> Set.of("asyncBefore", "asyncAfter", "calledElementBinding",
                                "calledElementVersion");
                        default -> Set.of("asyncBefore", "asyncAfter");
                    }, named(element));
            if (id.isEmpty()) throw new Refusal(workflow, DIALECT, "The " + where + " has no id; give it one");
            if (kind.equals("startEvent")) {
                if (start != null) {
                    throw new Refusal(workflow, DIALECT, "The " + where + " is a second start event; keep one");
                }
                start = id;
            }
            if (kind.equals("endEvent")) {
                if (end != null) throw new Refusal(workflow, DIALECT, "The " + where + " is a second end event; keep one");
                end = id;
            }
            for (Element child : children(element)) {
                if (is(child, BPMN, "documentation") || is(child, BPMN, "incoming") || is(child, BPMN, "outgoing")) {
                    continue;
                }
                if (is(child, BPMN, "extensionElements") && (kind.equals("serviceTask") || kind.equals("callActivity"))) {
                    extensions(child, element);
                } else {
                    throw outside(child, element);
                }
            }
            steps.put(id, element);
            if (kind.equals("serviceTask")) task(element, where);
            if (kind.equals("callActivity")) call(element, where);
        }

        /** A task's retry cycle, and a call's data copied by name; nothing else. */
        private void extensions(Element extensions, Element step) throws Refusal {
            attributes(extensions, Set.of("id"), Set.of(), "the extensionElements of " + named(step));
            boolean task = step.getLocalName().equals("serviceTask");
            for (Element child : children(extensions)) {
                if (task && is(child, CAMUNDA, "failedJobRetryTimeCycle")) {
                    attributes(child, Set.of(), Set.of(), "the retry cycle of " + named(step));
                    if (cycles.put(step.getAttribute("id"), child) != null) {
                        throw new Refusal(workflow, DIALECT, "The " + named(step) + of() + " has a second retry cycle; "
                                + "keep one");
                    }
                } else if (!task && (is(child, CAMUNDA, "in") || is(child, CAMUNDA, "out"))) {
                    copy(child, step);
                } else {
                    throw outside(child, step);
                }
            }
        }

        /** A {@code camunda:in} or {@code camunda:out}: one data item, by its source and target names, kept in order. */
        private void copy(Element copy, Element call) throws Refusal {
            String where = named(copy) + " of " + named(call) + of();
            if (copy.hasAttribute("sourceExpression")) {
                throw new Refusal(workflow, DIALECT, "The " + where + " names data by an expression; copy each data "
                        + "item by name, with source and target");
            }
            if (copy.hasAttribute("variables")) {
                throw new Refusal(workflow, DIALECT, "The " + where + " copies all data; name each data item to copy, "
                        + "with source and target");
            }
            attributes(copy, Set.of("source", "target"), Set.of(), named(copy) + " of " + named(call));
            if (!copy.hasAttribute("source") || !copy.hasAttribute("target")) {
                throw new Refusal(workflow, DIALECT, "The " + where + " names no source or no target; name both");
            }
            if (!ITEM.matcher(copy.getAttribute("target")).matches()) {
                throw new Refusal(workflow, DIALECT, "The " + where + " has a target that breaks the data name rule; "
                        + "name it with at least one character and no control character or character outside the "
                        + "Basic Multilingual Plane");
            }
            (copy.getLocalName().equals("in") ? ins : outs).computeIfAbsent(call.getAttribute("id"), id -> new ArrayList<>())
                    .add(new Step.Copy(copy.getAttribute("source"), copy.getAttribute("target")));
        }

        /** A service task: an external task with its job type, its retry cycle in its form, the job type's rules. */
        private void task(Element element, String where) throws Refusal {
            String id = element.getAttribute("id");
            String type = element.getAttributeNS(CAMUNDA, "topic");
            if (!"external".equals(element.getAttributeNS(CAMUNDA, "type")) || type.isEmpty()) {
                throw new Refusal(workflow, DIALECT, "The " + where + " is not an external task that names its job "
                        + "type; set camunda:type to external and name the job type in camunda:topic");
            }
            int tries = TRIES;
            Duration wait = WAIT;
            Element cycle = cycles.get(id);
            if (cycle != null) {
                Matcher m = CYCLE.matcher(cycle.getTextContent().trim());
                Duration written = null;
                try {
                    if (m.matches()) written = Duration.parse(m.group(2));
                } catch (DateTimeParseException e) {
                    written = null;
                }
                if (written == null || written.isNegative()) {
                    throw new Refusal(workflow, DIALECT, "The retry cycle of " + where + " is not of the form "
                            + "R<n>/<duration>, n from 1 to 999999999 and the duration at least zero in days, hours, "
                            + "minutes and seconds, at most nine digits after the seconds' point and under 2^63 seconds "
                            + "in all; write it as R5/PT10S is written");
                }
                tries = Integer.parseInt(m.group(1));
                wait = written;
            }
            if (type.startsWith("_")) {
                throw new Refusal(workflow, RESERVED, "The job type '" + type + "' of " + where + " begins with _, "
                        + "which the product keeps for itself; rename it");
            }
            if (type.length() > NAME || !TYPE.matcher(type).matches()) {
                throw new Refusal(workflow, GRAMMAR, "The job type '" + type + "' of " + where + " breaks the job type "
                        + "rule; name it with " + TYPE_RULE);
            }
            formed.put(id, Step.task(id, type, tries, wait));
        }

        /** A call: the workflow it starts, and which of its versions. */
        private void call(Element element, String where) throws Refusal {
            String id = element.getAttribute("id");
            if (!element.hasAttribute("calledElement")) {
                throw new Refusal(workflow, DIALECT, "The " + where + " names no workflow to start; name it in "
                        + "calledElement");
            }
            boolean numbered = element.hasAttributeNS(CAMUNDA, "calledElementVersion");
            String binding = element.hasAttributeNS(CAMUNDA, "calledElementBinding")
                    ? element.getAttributeNS(CAMUNDA, "calledElementBinding") : "latest";
            Step.Binding asked = switch (binding) {
                case "latest" -> Step.Binding.LATEST;
                case "version" -> Step.Binding.NUMBER;
                case "deployment" -> Step.Binding.LOAD;
                case "versionTag" -> throw new Refusal(workflow, DIALECT, "The " + where + " asks for a version by its "
                        + "tag, which the product does not keep; ask for the latest version, a version by its number, "
                        + "or the version loaded together with it");
                default -> throw new Refusal(workflow, DIALECT, "The " + where + " asks for a version as the product "
                        + "does not; set camunda:calledElementBinding to latest, version or deployment");
            };
            Long version = null;
            if (asked == Step.Binding.NUMBER) {
                String number = element.getAttributeNS(CAMUNDA, "calledElementVersion");
                if (!NUMBER.matcher(number).matches()) {
                    throw new Refusal(workflow, DIALECT, "The " + where + " asks for a version by its number and names "
                            + "no number of at least 1; set camunda:calledElementVersion");
                }
                version = Long.parseLong(number);
            } else if (numbered) {
                throw new Refusal(workflow, DIALECT, "The " + where + " names a version's number but does not ask for a "
                        + "version by its number; remove camunda:calledElementVersion, or set "
                        + "camunda:calledElementBinding to version");
            }
            formed.put(id, Step.call(id, element.getAttribute("calledElement"), asked, version,
                    ins.getOrDefault(id, List.of()), outs.getOrDefault(id, List.of())));
        }

        /** A sequence flow: two steps' ids and no condition. */
        private void flow(Element element) throws Refusal {
            attributes(element, Set.of("id", "name", "sourceRef", "targetRef"), Set.of(), named(element));
            for (Element child : children(element)) {
                if (is(child, BPMN, "documentation")) continue;
                if (is(child, BPMN, "conditionExpression")) {
                    throw new Refusal(workflow, DIALECT, "The " + named(element) + of() + " has a condition; remove "
                            + "it, so that each step follows the one before it unconditioned");
                }
                throw outside(child, element);
            }
            flows.add(element);
        }

        /**
         * The steps after the start event in the order of their line: every step has one next step, but the end event,
         * which has none, and every step stands on the line.
         */
        private List<String> line() throws Refusal {
            if (start == null) {
                throw new Refusal(workflow, DIALECT, "The process " + workflow + " has no start event; add one, with "
                        + "no trigger");
            }
            if (end == null) {
                throw new Refusal(workflow, DIALECT, "The process " + workflow + " has no end event; add one, with no "
                        + "trigger");
            }
            Map<String, String> next = new HashMap<>();
            Set<String> reached = new HashSet<>();
            for (Element flow : flows) {
                String from = flow.getAttribute("sourceRef");
                String to = flow.getAttribute("targetRef");
                String where = "The " + named(flow) + of();
                if (!steps.containsKey(from) || !steps.containsKey(to)) {
                    throw new Refusal(workflow, DIALECT, where + " does not join two steps; join a step to the next "
                            + "one with it, or remove it");
                }
                if (from.equals(end)) {
                    throw new Refusal(workflow, DIALECT, where + " leaves the end event " + end + "; remove it, the "
                            + "end event is the last step");
                }
                if (to.equals(start)) {
                    throw new Refusal(workflow, DIALECT, where + " leads into the start event " + start + "; remove "
                            + "it, the start event is the first step");
                }
                if (next.containsKey(from)) {
                    throw new Refusal(workflow, DIALECT, where + " gives step " + from + " a second next step; remove "
                            + "it, so that every step has one next step");
                }
                if (!reached.add(to)) {
                    throw new Refusal(workflow, DIALECT, where + " gives step " + to + " a second step before it; "
                            + "remove it, so that every step follows one step");
                }
                next.put(from, to);
            }
            // No flow leads into the start event and none into a step twice, so the walk from it reaches no step again.
            List<String> line = new ArrayList<>();
            Set<String> on = new HashSet<>(Set.of(start));
            for (String at = start; !at.equals(end); ) {
                String to = next.get(at);
                if (to == null) {
                    throw new Refusal(workflow, DIALECT, "The " + named(steps.get(at)) + of() + " has no next step; "
                            + "join it to the step after it, or to the end event");
                }
                on.add(to);
                line.add(to);
                at = to;
            }
            for (Map.Entry<String, Element> step : steps.entrySet()) {
                if (!on.contains(step.getKey())) {
                    throw new Refusal(workflow, DIALECT, "The " + named(step.getValue()) + of() + " is not on the line "
                            + "from the start event to the end event; join it into the line, or remove it");
                }
            }
            return line;
        }

        private List<Step> form(List<String> line) {
            List<Step> form = new ArrayList<>();
            for (String id : line) form.add(id.equals(end) ? Step.end(id) : formed.get(id));
            return form;
        }

        /**
         * Refuses an attribute the element may not carry: besides the namespace declarations, those named here, the
         * {@code camunda:} ones named here, and on the definitions the {@code modeler:} ones. An attribute the file
         * does
         * not hold, which the BPMN schema gives a default and the model library therefore adds, is not the file's.
         */
        private void attributes(Element element, Set<String> plain, Set<String> camunda, String where) throws Refusal {
            NamedNodeMap all = element.getAttributes();
            for (int k = 0; k < all.getLength(); k++) {
                Attr attribute = (Attr) all.item(k);
                if (!attribute.getSpecified()) continue;
                String namespace = attribute.getNamespaceURI();
                boolean allowed = namespace == null ? plain.contains(attribute.getLocalName())
                        : namespace.equals(XMLConstants.XMLNS_ATTRIBUTE_NS_URI)
                        || namespace.equals(CAMUNDA) && camunda.contains(attribute.getLocalName())
                        || namespace.equals(MODELER) && is(element, BPMN, "definitions");
                if (!allowed) {
                    String attributeName = CAMUNDA.equals(namespace) ? "camunda:" + attribute.getLocalName()
                            : attribute.getName();
                    throw new Refusal(workflow, DIALECT, "The attribute " + attributeName + " of " + where + of()
                            + " is outside what the product runs; remove it");
                }
            }
        }

        private Refusal outside(Element element, Element in) {
            return new Refusal(workflow, DIALECT, "The " + named(element) + (in == null ? "" : " of " + named(in)) + of()
                    + " is outside what the product runs; remove it");
        }

        /** Whose element a reason names: the workflow's, or the file's when it names none. */
        private String of() {
            return workflow == null ? " of the load's file " + place : " of workflow " + workflow;
        }
    }
}
