// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.workflow;

import com.threeai.zoumadi.engine.expression.Expression;
import com.threeai.zoumadi.engine.expression.Parameter;
import com.threeai.zoumadi.engine.expression.TimerTime;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The workflow reader. It reads one file of a load
 * with CIBSeven's model library and gives the file's workflow in its form, or the first check the file
 * fails, in the load's order: over the file's elements in the order they stand in it, each element's checks in the order
 * of the codes {@code VAL_UNSAFE_PROCESS_ID}, {@code VAL_BPMN_PARSE_FAILED}, {@code VAL_BPMN_DIALECT_VIOLATION},
 * {@code VAL_EXPRESSION_UNSUPPORTED}, {@code VAL_TOPIC_RESERVED}, {@code VAL_TOPIC_INVALID_GRAMMAR}; then the paths
 * its steps stand on, and last the loops of gateways and timer events only. The file's errors, the error events and the
 * deadlines on its tasks and calls and its error end events are read with their steps. It reads only the file it is given: never the broker, and never
 * another file.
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
    static final String EXPRESSION = "VAL_EXPRESSION_UNSUPPORTED";
    static final String RESERVED = "VAL_TOPIC_RESERVED";
    static final String GRAMMAR = "VAL_TOPIC_INVALID_GRAMMAR";

    /** The tries and the wait of a service task that gives no retry cycle. */
    static final int TRIES = 3;
    static final Duration WAIT = Duration.ofSeconds(10);

    private static final String BPMN = "http://www.omg.org/spec/BPMN/20100524/MODEL";
    private static final String BPMNDI = "http://www.omg.org/spec/BPMN/20100524/DI";
    private static final String CAMUNDA = "http://camunda.org/schema/1.0/bpmn";
    private static final String MODELER = "http://camunda.org/schema/modeler/1.0";
    private static final String ERROR = "errorEventDefinition";
    private static final String TIMER = "timerEventDefinition";
    /** A timer event in a path, as the file writes it. */
    private static final String CATCH = "intermediateCatchEvent";
    private static final String XSI = XMLConstants.W3C_XML_SCHEMA_INSTANCE_NS_URI;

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

    private static final String ITEM_RULE = "at least one character and no control character or character outside the "
            + "Basic Multilingual Plane";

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
        private final Set<String> ends = new HashSet<>();
        /** The default path each gateway names, when it names one. */
        private final Map<String, String> defaults = new HashMap<>();
        /** The text of each path's condition, by the path's element, when it has one. */
        private final Map<Element, String> conditions = new HashMap<>();
        /** The step each path of the process leaves, by the path's id, once a gateway's default asks. */
        private Map<String, String> leaving;
        private final Map<String, Element> steps = new LinkedHashMap<>();
        private final List<Element> flows = new ArrayList<>();
        private final Map<String, Step> formed = new HashMap<>();
        private final Map<String, Element> cycles = new HashMap<>();
        private final Map<String, Element> mappings = new HashMap<>();
        private final Map<String, List<Step.Copy>> ins = new HashMap<>();
        private final Map<String, List<Step.Copy>> outs = new HashMap<>();
        /** The file's errors by their ids: an event may name one that stands after it in the file. */
        private final Map<String, Element> errors = new HashMap<>();
        /** The kind of each element of the process, by its id, once an event on a boundary asks for the step it is on. */
        private Map<String, String> kinds;
        /** The error events and the deadlines by their ids, in the order of the file, each as it was read but for its path. */
        private final Map<String, Bound> events = new LinkedHashMap<>();
        /** Each step with a code an error event on it catches, the code null for every code: of one step no two the same. */
        private final Set<List<String>> catching = new HashSet<>();
        /** Each step's error events in the order of the file, by the step's id, once the steps are formed. */
        private Map<String, List<Step.Catch>> catches;
        /** Each step's deadlines in the order of the file, by the step's id, once the steps are formed. */
        private Map<String, List<Step.Deadline>> deadlines;
        /** The step the path of each event on a boundary leads to, by the event's id. */
        private final Map<String, String> leads = new HashMap<>();
        /** The error each error end event gives, by the end event's id. */
        private final Map<String, Step.EndError> thrown = new HashMap<>();

        /**
         * An event on a boundary as its element gives it, and the step it is on: a deadline with its time, or an error
         * event, whose time is null, with the code it catches or null and the items it names.
         */
        private record Bound(Element element, String on, TimerTime time, String code, String codeItem, String detailItem) {
        }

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
                if (is(child, BPMN, "error") && child.hasAttribute("id")) errors.putIfAbsent(child.getAttribute("id"), child);
            }
            for (Element child : children(definitions)) {
                if (is(child, BPMNDI, "BPMNDiagram")) continue;
                if (is(child, BPMN, "process")) process(child);
                else if (is(child, BPMN, "error")) error(child);
                else throw outside(child, null);
            }
            if (process == null) {
                throw new Refusal(null, DIALECT, inFile(place) + " holds no process; a workflow file holds one "
                        + "executable process");
            }
            return new Workflow(workflow, form(paths()));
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
                        || is(child, BPMN, "callActivity") || is(child, BPMN, "exclusiveGateway")
                        || is(child, BPMN, "intermediateCatchEvent")) {
                    step(child);
                } else if (is(child, BPMN, "boundaryEvent")) {
                    event(child);
                } else if (is(child, BPMN, "sequenceFlow")) {
                    flow(child);
                } else {
                    throw outside(child, null);
                }
            }
        }

        /** An error of the file: a code of at least one character or none, and a fixed detail. */
        private void error(Element element) throws Refusal {
            attributes(element, Set.of("id", "name", "errorCode"), Set.of("errorMessage"), named(element));
            for (Element child : children(element)) {
                if (!is(child, BPMN, "documentation")) throw outside(child, element);
            }
            String where = "The " + named(element) + of();
            if (element.hasAttribute("errorCode") && element.getAttribute("errorCode").isEmpty()) {
                throw new Refusal(workflow, DIALECT, where + " has an empty code; give it a code of at least one "
                        + "character, or remove errorCode");
            }
            if (element.getAttributeNS(CAMUNDA, "errorMessage").contains("${")) {
                throw new Refusal(workflow, DIALECT, where + " has a message that holds ${, which the product does not "
                        + "work out; write a fixed text");
            }
        }

        /**
         * An event on the boundary of a service task or a call, interrupting: an error event, with one error event
         * definition, or a deadline, with one timer event definition. An error event catches the code of the error it
         * names, or every code when it names none or one with no code; of one step no two catch the same.
         */
        private void event(Element element) throws Refusal {
            String id = element.getAttribute("id");
            String where = "The " + named(element) + of();
            attributes(element, Set.of("id", "name", "attachedToRef", "cancelActivity"), Set.of("asyncBefore", "asyncAfter"),
                    named(element));
            if (id.isEmpty()) throw new Refusal(workflow, DIALECT, where + " has no id; give it one");
            Element definition = definition(element, where, Set.of(ERROR, TIMER));
            if (definition == null) {
                throw new Refusal(workflow, DIALECT, where + " has no trigger; give it one error event definition or one "
                        + "timer event definition, or remove it");
            }
            boolean timer = is(definition, BPMN, TIMER);
            if (kinds == null) {
                kinds = new HashMap<>();
                for (Element child : children(process)) {
                    if (BPMN.equals(child.getNamespaceURI())) kinds.put(child.getAttribute("id"), child.getLocalName());
                }
            }
            String on = element.getAttribute("attachedToRef");
            if (!"serviceTask".equals(kinds.get(on)) && !"callActivity".equals(kinds.get(on))) {
                throw new Refusal(workflow, DIALECT, where + " is on no service task and no call; attach it to one, or "
                        + "remove it");
            }
            String interrupts = element.getAttribute("cancelActivity");
            if (interrupts.equals("false") || interrupts.equals("0")) {
                throw new Refusal(workflow, DIALECT, where + " does not interrupt its step; remove cancelActivity, "
                        + (timer ? "a timer event" : "an error event") + " on a step ends it");
            }
            if (timer) {
                events.put(id, new Bound(element, on, time(definition, element, where), null, null, null));
                return;
            }
            String code = null;
            if (definition.hasAttribute("errorRef")) {
                Element error = errors.get(definition.getAttribute("errorRef"));
                if (error == null) {
                    throw new Refusal(workflow, DIALECT, where + " names an error the file does not hold; name one of "
                            + "the file's errors in errorRef, or remove errorRef to catch every code");
                }
                if (error.hasAttribute("errorCode")) code = error.getAttribute("errorCode");
            }
            String codeItem = item(definition, "errorCodeVariable", where);
            String detailItem = item(definition, "errorMessageVariable", where);
            if (!catching.add(Arrays.asList(on, code))) {
                // The code is not repeated: a reason quotes no text of an error.
                throw new Refusal(workflow, DIALECT, where + (code == null ? " is its step's second error event that "
                        + "catches every code" : " is its step's second error event for one code") + "; keep one of "
                        + "the two");
            }
            events.put(id, new Bound(element, on, null, code, codeItem, detailItem));
        }

        /**
         * The one definition of an event, of one of the {@code kinds}, or null when it holds none; anything else it holds,
         * and a second definition, are refused.
         */
        private Element definition(Element event, String where, Set<String> kinds) throws Refusal {
            Element definition = null;
            for (Element child : children(event)) {
                if (is(child, BPMN, "documentation") || is(child, BPMN, "incoming") || is(child, BPMN, "outgoing")) {
                    continue;
                }
                if (!BPMN.equals(child.getNamespaceURI()) || !kinds.contains(child.getLocalName())) throw outside(child, event);
                if (definition != null) {
                    throw new Refusal(workflow, DIALECT, where + " has a second event definition; keep one");
                }
                definition = child;
            }
            if (definition == null || is(definition, BPMN, TIMER)) return definition;
            attributes(definition, Set.of("id", "errorRef"), Set.of("errorCodeVariable", "errorMessageVariable"),
                    "the error event definition of " + named(event));
            for (Element child : children(definition)) throw outside(child, event);
            return definition;
        }

        /**
         * The time of a timer event, from its definition: one duration or one date, a constant in the form of its place or
         * one whole expression the product reads, without the space around it.
         */
        private TimerTime time(Element definition, Element event, String where) throws Refusal {
            attributes(definition, Set.of("id"), Set.of(), "the timer event definition of " + named(event));
            // The schema gives a definition one time at most: the model library reads no file with a second.
            Element written = null;
            for (Element child : children(definition)) {
                if (is(child, BPMN, "timeCycle")) {
                    throw new Refusal(workflow, DIALECT, where + " has a repeating time, which the product does not run; give "
                            + "it one duration in timeDuration or one date in timeDate");
                }
                if (!is(child, BPMN, "timeDuration") && !is(child, BPMN, "timeDate")) throw outside(child, event);
                written = child;
            }
            if (written == null) {
                throw new Refusal(workflow, DIALECT, where + " has no time; give it one duration in timeDuration or one date "
                        + "in timeDate");
            }
            String of = "The " + written.getLocalName() + " of " + named(event) + of();
            boolean script = formal(written, event, of);
            boolean duration = written.getLocalName().equals("timeDuration");
            TimerTime.Read read = TimerTime.read(duration ? TimerTime.Place.DURATION : TimerTime.Place.DATE,
                    written.getTextContent());
            if (script) throw new Refusal(workflow, EXPRESSION, of + " is a script; write a constant, or one whole ${...}");
            return switch (read) {
                case TimerTime.Accepted accepted -> accepted.time();
                case TimerTime.Unsupported unsupported -> throw new Refusal(workflow, EXPRESSION, of + " holds "
                        + unsupported.why().holds() + "; " + unsupported.why().change());
                case TimerTime.OutOfForm form -> throw new Refusal(workflow, DIALECT, of + (duration ? " is not in the form "
                        + "of a duration; write it as PT10M, P1DT12H or P1M is written, each number whole and of at most "
                        + "nine digits, or as one whole ${...}" : " is not in the form of a date; write it with its day, its "
                        + "hour and minute and its time zone, as 2027-03-01T12:00:00Z is written, or as one whole ${...}"));
            };
        }

        /**
         * Checks an element that holds an expression, a path's condition or a timer event's time, of {@code in}: its
         * attributes, no element inside it, and a formal expression when it names its type. Whether it is a script, which
         * no such element may be.
         */
        private boolean formal(Element expression, Element in, String where) throws Refusal {
            attributes(expression, Set.of("id", "language"), Set.of("resource"), (is(expression, BPMN, "conditionExpression")
                    ? "the condition of " : "the " + expression.getLocalName() + " of ") + named(in));
            for (Element child : children(expression)) throw outside(child, in);
            String type = expression.getAttributeNS(XSI, "type");
            if (!type.isEmpty() && !type.substring(type.indexOf(':') + 1).equals("tFormalExpression")) {
                throw new Refusal(workflow, DIALECT, where + " is of a type the product does not read; make it a "
                        + "tFormalExpression");
            }
            return expression.hasAttribute("language") || expression.hasAttributeNS(CAMUNDA, "resource");
        }

        /** The item an error event names in {@code attribute}, or null when it names none. */
        private String item(Element definition, String attribute, String where) throws Refusal {
            if (!definition.hasAttributeNS(CAMUNDA, attribute)) return null;
            String item = definition.getAttributeNS(CAMUNDA, attribute);
            if (!ITEM.matcher(item).matches()) {
                throw new Refusal(workflow, DIALECT, where + " names in camunda:" + attribute + " an item that breaks the "
                        + "data name rule; name it with " + ITEM_RULE);
            }
            return item;
        }

        /** An error end event: it names an error of the file that has a code; the items it names are not read. */
        private void thrown(Element end, Element definition, String where) throws Refusal {
            Element error = errors.get(definition.getAttribute("errorRef"));
            if (!definition.hasAttribute("errorRef")) {
                throw new Refusal(workflow, DIALECT, "The " + where + " names no error; name in errorRef one of the "
                        + "file's errors that has a code");
            }
            if (error == null) {
                throw new Refusal(workflow, DIALECT, "The " + where + " names an error the file does not hold; name in "
                        + "errorRef one of the file's errors that has a code");
            }
            if (!error.hasAttribute("errorCode")) {
                throw new Refusal(workflow, DIALECT, "The " + where + " names an error with no code; give that error a "
                        + "code, or name another");
            }
            thrown.put(end.getAttribute("id"), new Step.EndError(error.getAttribute("errorCode"),
                    error.hasAttributeNS(CAMUNDA, "errorMessage") ? error.getAttributeNS(CAMUNDA, "errorMessage") : null));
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
            attributes(element, switch (kind) {
                        case "callActivity" -> Set.of("id", "name", "calledElement");
                        case "exclusiveGateway" -> Set.of("id", "name", "default");
                        default -> Set.of("id", "name");
                    }, switch (kind) {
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
                ends.add(id);
                Element definition = definition(element, "The " + where, Set.of(ERROR));
                if (definition != null) thrown(element, definition, where);
            } else if (kind.equals(CATCH)) {
                Element definition = definition(element, "The " + where, Set.of(TIMER));
                if (definition == null) {
                    throw new Refusal(workflow, DIALECT, "The " + where + " has no trigger; give it one timer event "
                            + "definition, or remove it");
                }
                formed.put(id, Step.timer(id, time(definition, element, "The " + where)));
            } else {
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
            }
            steps.put(id, element);
            if (kind.equals("serviceTask")) task(element, where);
            if (kind.equals("callActivity")) call(element, where);
            if (kind.equals("exclusiveGateway") && element.hasAttribute("default")) standard(element, where);
        }

        /** A gateway's default: one of the paths that leave it, wherever in the process the file holds that path. */
        private void standard(Element gateway, String where) throws Refusal {
            String named = gateway.getAttribute("default");
            if (leaving == null) {
                leaving = new HashMap<>();
                for (Element child : children(process)) {
                    if (is(child, BPMN, "sequenceFlow")) leaving.put(child.getAttribute("id"), child.getAttribute("sourceRef"));
                }
            }
            if (!gateway.getAttribute("id").equals(leaving.get(named))) {
                throw new Refusal(workflow, DIALECT, "The " + where + " names a default path that does not leave it; name "
                        + "one of its own paths in default, or remove it");
            }
            defaults.put(gateway.getAttribute("id"), named);
        }

        /** A task's retry cycle and its parameters, and a call's data copied by name; nothing else. */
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
                } else if (task && is(child, CAMUNDA, "inputOutput")) {
                    mapping(child, step);
                } else if (!task && (is(child, CAMUNDA, "in") || is(child, CAMUNDA, "out"))) {
                    copy(child, step);
                } else {
                    throw outside(child, step);
                }
            }
        }

        /** A task's parameters, each with its name; what their bodies hold is read after the task's own checks. */
        private void mapping(Element mapping, Element task) throws Refusal {
            attributes(mapping, Set.of(), Set.of(), named(mapping) + " of " + named(task));
            if (mappings.put(task.getAttribute("id"), mapping) != null) {
                throw new Refusal(workflow, DIALECT, "The " + named(task) + of() + " has a second camunda:inputOutput; "
                        + "keep its parameters in one");
            }
            for (Element child : children(mapping)) {
                if (!is(child, CAMUNDA, "inputParameter") && !is(child, CAMUNDA, "outputParameter")) {
                    throw outside(child, task);
                }
                attributes(child, Set.of("name"), Set.of(), named(child) + " of " + named(task));
                if (!ITEM.matcher(child.getAttribute("name")).matches()) {
                    throw new Refusal(workflow, DIALECT, "A " + named(child) + " of " + named(task) + of() + " has no name "
                            + "or one that breaks the data name rule; name it with " + ITEM_RULE);
                }
                for (Element inside : children(child)) {
                    if (!is(inside, CAMUNDA, "list") && !is(inside, CAMUNDA, "map") && !is(inside, CAMUNDA, "script")) {
                        throw outside(inside, task);
                    }
                }
            }
        }

        /** A task's inputs or its outputs, in the order of the file, each body one the product reads. */
        private void parameters(Element task, List<Step.Parameter> inputs, List<Step.Parameter> outputs) throws Refusal {
            Element mapping = mappings.get(task.getAttribute("id"));
            if (mapping == null) return;
            for (Element parameter : children(mapping)) {
                String name = parameter.getAttribute("name");
                String where = named(parameter) + " " + name + " of " + named(task) + of();
                for (Element inside : children(parameter)) {
                    throw new Refusal(workflow, EXPRESSION, "The " + where + " is a " + named(inside) + "; write a constant "
                            + "text, nothing, or one whole ${...}");
                }
                String body = parameter.getTextContent().trim();
                if (Parameter.read(body) instanceof Expression.Refused refused) {
                    throw new Refusal(workflow, EXPRESSION, "The " + where + " holds " + refused.holds() + "; "
                            + refused.change());
                }
                (parameter.getLocalName().equals("inputParameter") ? inputs : outputs).add(new Step.Parameter(name, body));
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
                        + "name it with " + ITEM_RULE);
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
            List<Step.Parameter> inputs = new ArrayList<>();
            List<Step.Parameter> outputs = new ArrayList<>();
            parameters(element, inputs, outputs);
            if (type.startsWith("_")) {
                throw new Refusal(workflow, RESERVED, "The job type '" + type + "' of " + where + " begins with _, "
                        + "which the product keeps for itself; rename it");
            }
            if (type.length() > NAME || !TYPE.matcher(type).matches()) {
                throw new Refusal(workflow, GRAMMAR, "The job type '" + type + "' of " + where + " breaks the job type "
                        + "rule; name it with " + TYPE_RULE);
            }
            formed.put(id, Step.task(id, type, tries, wait).with(inputs, outputs));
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

        /** A sequence flow: two steps' ids, and a condition when it has one, of a form the product reads. */
        private void flow(Element element) throws Refusal {
            attributes(element, Set.of("id", "name", "sourceRef", "targetRef"), Set.of(), named(element));
            Element condition = null;
            for (Element child : children(element)) {
                if (is(child, BPMN, "documentation")) continue;
                if (!is(child, BPMN, "conditionExpression")) throw outside(child, element);
                condition = child;
            }
            if (condition != null) conditions.put(element, condition(condition, element));
            flows.add(element);
        }

        /** A path's condition: one whole expression the product reads, without the space around it. */
        private String condition(Element condition, Element flow) throws Refusal {
            String where = "The condition of " + named(flow) + of();
            if (formal(condition, flow, where)) {
                throw new Refusal(workflow, EXPRESSION, where + " is a script; write it as one whole ${...}");
            }
            String text = condition.getTextContent().trim();
            if (Expression.condition(text) instanceof Expression.Refused refused) {
                throw new Refusal(workflow, EXPRESSION, where + " holds " + refused.holds() + "; " + refused.change());
            }
            return text;
        }

        /**
         * The paths out of each step, in the order of the file. Each joins two steps; a task, a call, a timer event in a
         * path and the start event have one, with no condition; of a gateway with more than one, each has a condition but its default; an end
         * event has none. An event on a boundary has one path out, to a step and with no condition, and none in; its path is not
         * the one path out of the step it is on, and counts as one that leads on from that step: every
         * step stands on a path from the start event to an end event, and no loop is of gateways and timer events only.
         */
        private Map<String, List<Element>> paths() throws Refusal {
            if (start == null) {
                throw new Refusal(workflow, DIALECT, "The process " + workflow + " has no start event; add one, with "
                        + "no trigger");
            }
            if (ends.isEmpty()) {
                throw new Refusal(workflow, DIALECT, "The process " + workflow + " has no end event; add one, with no "
                        + "trigger");
            }
            Map<String, Integer> leaving = new HashMap<>();
            for (Element flow : flows) leaving.merge(flow.getAttribute("sourceRef"), 1, Integer::sum);
            Map<String, List<Element>> out = new HashMap<>();
            Map<String, List<String>> from = new HashMap<>();
            for (Element flow : flows) {
                String source = flow.getAttribute("sourceRef");
                String target = flow.getAttribute("targetRef");
                if (events.containsKey(source) || events.containsKey(target)) {
                    caught(flow, source, target);
                    continue;
                }
                path(flow, source, target, leaving.get(source), out.containsKey(source));
                out.computeIfAbsent(source, id -> new ArrayList<>()).add(flow);
                from.computeIfAbsent(target, id -> new ArrayList<>()).add(source);
            }
            Map<String, List<String>> caught = new HashMap<>();
            for (Map.Entry<String, Bound> event : events.entrySet()) {
                if (!leads.containsKey(event.getKey())) {
                    throw new Refusal(workflow, DIALECT, "The " + named(event.getValue().element()) + of() + " has no path "
                            + "out; join it to the step that goes on after "
                            + (event.getValue().time() == null ? "its error" : "its time has come"));
                }
                String step = event.getValue().on();
                String to = leads.get(event.getKey());
                caught.computeIfAbsent(step, id -> new ArrayList<>()).add(to);
                from.computeIfAbsent(to, id -> new ArrayList<>()).add(step);
            }
            Set<String> reached = reached(Set.of(start), id -> {
                List<String> next = targets(out, id);
                next.addAll(caught.getOrDefault(id, List.of()));
                return next;
            });
            Set<String> ending = reached(ends, id -> from.getOrDefault(id, List.of()));
            for (Map.Entry<String, Element> step : steps.entrySet()) {
                String where = "The " + named(step.getValue()) + of();
                if (!ends.contains(step.getKey()) && !out.containsKey(step.getKey())) {
                    throw new Refusal(workflow, DIALECT, where + " has no next step; join it to the step after it, or to "
                            + "an end event");
                }
            }
            for (Map.Entry<String, Element> step : steps.entrySet()) {
                // The start event itself is left out: when it leads to no end event, neither does the step after it.
                if (step.getKey().equals(start)) continue;
                String where = "The " + named(step.getValue()) + of();
                if (!reached.contains(step.getKey()) || !ending.contains(step.getKey())) {
                    throw new Refusal(workflow, DIALECT, where + " is not on a path from the start event to an end event; "
                            + "join it into one, or remove it");
                }
            }
            loop(out);
            return out;
        }

        /** A path that leaves an event on a boundary or leads into one: the event's one path out, to a step, with no condition. */
        private void caught(Element flow, String source, String target) throws Refusal {
            String where = "The " + named(flow) + of();
            if (events.containsKey(target)) {
                throw new Refusal(workflow, DIALECT, "The " + named(events.get(target).element()) + of() + " has a path in; "
                        + "remove that path, " + (events.get(target).time() == null ? "an error event is entered only by an "
                        + "error of its step" : "a timer event on a step is entered only when its time comes"));
            }
            if (!steps.containsKey(target)) {
                throw new Refusal(workflow, DIALECT, where + " does not join two steps; join the event to a step "
                        + "with it, or remove it");
            }
            if (target.equals(start)) {
                throw new Refusal(workflow, DIALECT, where + " leads into the start event " + start + "; remove "
                        + "it, the start event is the first step");
            }
            if (conditions.containsKey(flow)) {
                throw new Refusal(workflow, DIALECT, where + " has a condition and does not leave an exclusive gateway; "
                        + "remove the condition, or choose the path at an exclusive gateway");
            }
            if (leads.put(source, target) != null) {
                throw new Refusal(workflow, DIALECT, "The " + named(events.get(source).element()) + of() + " has more than "
                        + "one path out; keep one");
            }
        }

        /** One path's checks, by the step it leaves, which {@code leaving} paths leave, one before it when {@code more}. */
        private void path(Element flow, String source, String target, int leaving, boolean more) throws Refusal {
            String where = "The " + named(flow) + of();
            if (!steps.containsKey(source) || !steps.containsKey(target)) {
                throw new Refusal(workflow, DIALECT, where + " does not join two steps; join a step to the next "
                        + "one with it, or remove it");
            }
            if (ends.contains(source)) {
                throw new Refusal(workflow, DIALECT, where + " leaves the end event " + source + "; remove it, an "
                        + "end event is the last step of its path");
            }
            if (target.equals(start)) {
                throw new Refusal(workflow, DIALECT, where + " leads into the start event " + start + "; remove "
                        + "it, the start event is the first step");
            }
            boolean conditioned = conditions.containsKey(flow);
            if (!is(steps.get(source), BPMN, "exclusiveGateway")) {
                if (conditioned) {
                    throw new Refusal(workflow, DIALECT, where + " has a condition and does not leave an exclusive gateway; "
                            + "remove the condition, or choose the path at an exclusive gateway");
                }
                if (more) {
                    throw new Refusal(workflow, DIALECT, where + " gives step " + source + " a second next step; remove "
                            + "it, or choose between the two at an exclusive gateway");
                }
            } else if (!flow.hasAttribute("id")) {
                throw new Refusal(workflow, DIALECT, "A path of " + named(steps.get(source)) + of() + " has no id; give it one");
            } else if (leaving > 1 && !conditioned && !flow.getAttribute("id").equals(defaults.get(source))) {
                throw new Refusal(workflow, DIALECT, where + " has no condition and is not the default path of "
                        + named(steps.get(source)) + "; give it a condition, or name it in the gateway's default");
            }
        }

        private static List<String> targets(Map<String, List<Element>> out, String id) {
            List<String> targets = new ArrayList<>();
            for (Element flow : out.getOrDefault(id, List.of())) targets.add(flow.getAttribute("targetRef"));
            return targets;
        }

        /** Every step reached from {@code first}, themselves among them, going on from each by {@code next}. */
        private static Set<String> reached(Set<String> first, Function<String, List<String>> next) {
            Set<String> reached = new HashSet<>(first);
            Deque<String> open = new ArrayDeque<>(first);
            while (!open.isEmpty()) {
                for (String to : next.apply(open.pop())) {
                    if (reached.add(to)) open.push(to);
                }
            }
            return reached;
        }

        /**
         * Refuses a loop of gateways and timer events only: an instance that enters it would never leave. The walk goes
         * from one of them to the next and keeps the way it came, so that each is gone through once; a path back to one on
         * that way is a loop, named by the first of its elements in the file.
         */
        private void loop(Map<String, List<Element>> out) throws Refusal {
            Set<String> done = new HashSet<>();
            for (Map.Entry<String, Element> step : steps.entrySet()) {
                if (!passed(step.getValue()) || !done.add(step.getKey())) continue;
                Map<String, Iterator<String>> way = new LinkedHashMap<>();
                Deque<String> stack = new ArrayDeque<>();
                stack.push(step.getKey());
                way.put(step.getKey(), targets(out, step.getKey()).iterator());
                while (!stack.isEmpty()) {
                    Iterator<String> left = way.get(stack.peek());
                    if (!left.hasNext()) {
                        way.remove(stack.pop());
                        continue;
                    }
                    String to = left.next();
                    if (way.containsKey(to)) throw looped(to, way.keySet());
                    if (passed(steps.get(to)) && done.add(to)) {
                        stack.push(to);
                        way.put(to, targets(out, to).iterator());
                    }
                }
            }
        }

        /** Whether an instance goes through the step with no job and no call: a gateway, or a timer event in a path. */
        private static boolean passed(Element step) {
            return is(step, BPMN, "exclusiveGateway") || is(step, BPMN, CATCH);
        }

        private Refusal looped(String to, Set<String> way) {
            Set<String> loop = new HashSet<>();
            boolean in = false;
            for (String step : way) {
                in |= step.equals(to);
                if (in) loop.add(step);
            }
            String first = null;
            for (String id : steps.keySet()) {
                if (first == null && loop.contains(id)) first = id;
            }
            return new Refusal(workflow, DIALECT, "The " + named(steps.get(first)) + of() + " is in a loop of gateways and "
                    + "timer events only, which an instance would never leave; put a service task or a call in the loop, or remove a path of it");
        }

        /** The steps: the one the start event leads to, then the others in the order of the file. */
        private List<Step> form(Map<String, List<Element>> out) {
            String first = targets(out, start).get(0);
            List<Step> form = new ArrayList<>(List.of(form(first, out)));
            for (String id : steps.keySet()) {
                if (!id.equals(first) && !id.equals(start)) form.add(form(id, out));
            }
            return form;
        }

        private Step form(String id, Map<String, List<Element>> out) {
            if (ends.contains(id)) return Step.end(id, thrown.get(id));
            if (formed.containsKey(id)) {
                if (catches == null) {
                    catches = new HashMap<>();
                    deadlines = new HashMap<>();
                    for (Map.Entry<String, Bound> event : events.entrySet()) {
                        Bound read = event.getValue();
                        if (read.time() != null) {
                            deadlines.computeIfAbsent(read.on(), on -> new ArrayList<>()).add(new Step.Deadline(
                                    event.getKey(), read.time(), leads.get(event.getKey())));
                            continue;
                        }
                        catches.computeIfAbsent(read.on(), on -> new ArrayList<>()).add(new Step.Catch(event.getKey(),
                                read.code(), leads.get(event.getKey()), read.codeItem(), read.detailItem()));
                    }
                }
                return formed.get(id).to(targets(out, id).get(0)).catching(catches.getOrDefault(id, List.of()))
                        .until(deadlines.getOrDefault(id, List.of()));
            }
            List<Step.Path> paths = new ArrayList<>();
            for (Element flow : out.get(id)) {
                paths.add(new Step.Path(flow.getAttribute("id"), flow.getAttribute("targetRef"), conditions.get(flow)));
            }
            return Step.gateway(id, paths, defaults.get(id));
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
                        || namespace.equals(MODELER) && is(element, BPMN, "definitions")
                        || namespace.equals(XSI) && (is(element, BPMN, "conditionExpression")
                        || is(element, BPMN, "timeDuration") || is(element, BPMN, "timeDate"));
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
