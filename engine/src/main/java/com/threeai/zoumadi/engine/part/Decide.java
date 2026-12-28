// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.threeai.zoumadi.engine.expression.NoValue;
import com.threeai.zoumadi.engine.expression.Result;
import com.threeai.zoumadi.engine.expression.TimerTime;
import com.threeai.zoumadi.engine.expression.Value;
import com.threeai.zoumadi.engine.expression.WorkOut;
import com.threeai.zoumadi.engine.workflow.Step;
import com.threeai.zoumadi.engine.workflow.Workflow;
import com.threeai.zoumadi.engine.workflow.WorkflowReader;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.threeai.zoumadi.engine.part.Forms.JSON;
import static com.threeai.zoumadi.engine.part.Forms.bytes;
import static com.threeai.zoumadi.engine.part.Forms.field;

/**
 * The decisions of a part's commands: from a command, and the records
 * read for it, the records to write and the outcome. It reads neither the broker nor the clock, so the same command, the
 * same records and, where a decision asks for it, the same moment give the same decision; the part processor makes the
 * reads and the write.
 */
final class Decide {

    static final String UNDECODABLE = "VAL_ENVELOPE_UNDECODABLE";
    static final String MISMATCH = "VAL_COMMAND_CARRIER_MISMATCH";
    static final String TOO_LARGE = "VAL_PAYLOAD_TOO_LARGE";
    static final String UNFORESEEN = "SYS_FOLD_UNPROCESSABLE";
    static final String NOT_FOUND = "RES_NOT_FOUND";
    static final String INVALID_STATE = "BUS_INVALID_STATE";
    static final String RESTRICTED = "RES_INSTANCE_RESTRICTED";

    private Decide() {
    }

    /** Decides a command that names nothing to read: a start, or a command refused before any read. */
    static Decision of(int part, long position, String subject, byte[] body, Head head, Decision.Limits limits) {
        return of(part, position, subject, body, head, limits, Found.NOTHING, Steps.NONE);
    }

    /**
     * Decides the command the broker accepted at {@code position} on {@code subject}, against the part's head, with
     * what the part processor read for it as {@link #needs} says.
     */
    static Decision of(int part, long position, String subject, byte[] body, Head head, Decision.Limits limits,
                       Found found, Steps steps) {
        Channel channel = Channel.of(subject);
        Made made = new Made(part, position, channel.sender(), head, limits);
        JsonNode command = Forms.read(body);
        // 1. The command can be read: a JSON object, each field of its kind in its form.
        if (command == null || !command.isObject()) return made.refused(UNDECODABLE, "The command is not a JSON object");
        String broken = channel.kind() == null ? null : broken(channel.kind(), command);
        if (broken != null) return made.refused(UNDECODABLE, "The command's " + broken + " is not in its form");
        // 2. It was sent as the kind of command it says.
        if (!channel.fits()) {
            return made.refused(MISMATCH, "The command's channel names no kind of command this engine decides, "
                    + "with what that kind's channel names");
        }
        if (channel.kind() == Kind.LOAD && part != 1) {
            return made.refused(MISMATCH, "Part one decides every load; send the load on part one's channel");
        }
        if (channel.kind() == Kind.START) {
            try {
                return start(made, channel, command, body.length, limits, found, steps);
            } catch (More more) {
                return Decision.needing(more.needs);
            } catch (RuntimeException e) {
                // An error the decision did not foresee: no instance is made.
                return made.refused(UNFORESEEN, "The engine met an error it did not foresee while deciding the start");
            }
        }
        // 3. It carries every field its kind needs.
        String missing = missing(channel.kind(), command);
        if (missing != null) return made.refused("VAL_REQUIRED_FIELD", "The command carries no " + missing);
        return switch (channel.kind()) {
            case RETRY, RESTRICT, LIFT, CANCEL -> operator(made, channel.kind(), command, body.length, limits, found, steps);
            case TAKE, WORKING, DONE, FAILURE, ERROR ->
                    worker(made, channel, command, body.length, limits, found, steps);
            case WAIT_PASSED, BOUND_PASSED -> keeper(made, channel.kind(), command, body.length, limits, found);
            case TIME_PASSED -> timePassed(made, command, body.length, limits, found, steps);
            case GO_ON -> goOn(made, command, body.length, limits, found, steps);
            case LOAD -> load(made, command, body.length, limits, found);
            case START -> throw new IllegalStateException("a start is decided above");
        };
    }

    /**
     * What the decision of a command reads; nothing for a start, and nothing for a command the
     * checks that need no read refuse, an identity of another part among them.
     */
    static Needs needs(int part, String subject, byte[] body, Decision.Limits limits) {
        Channel channel = Channel.of(subject);
        JsonNode command = Forms.read(body);
        if (command == null || !command.isObject() || channel.kind() == null
                || broken(channel.kind(), command) != null || !channel.fits() || missing(channel.kind(), command) != null) {
            return Needs.NOTHING;
        }
        return switch (channel.kind()) {
            case RETRY, RESTRICT, LIFT, CANCEL -> {
                String instance = command.get("instance").asText();
                // A retry gives the job the tries of its step's version; a retry and a lift at a call ask
                // the call of that version.
                yield Forms.ofPart(instance, part)
                        ? new Needs(instance, null, channel.kind() != Kind.RESTRICT,
                        channel.kind() == Kind.RETRY || channel.kind() == Kind.LIFT)
                        : Needs.NOTHING;
            }
            case TAKE, WORKING, DONE, FAILURE, ERROR -> {
                String instance = command.get("instance").asText();
                String job = command.get("job").asText();
                // A done asks the step after the job's, a failure the wait of the job's step, a business error the
                // error events of the job's step: each its version's.
                yield !Forms.ofPart(instance, part) ? Needs.NOTHING
                        : new Needs(instance, Forms.ofPart(job, part) ? job : null, false,
                        channel.kind() == Kind.DONE || channel.kind() == Kind.FAILURE || channel.kind() == Kind.ERROR);
            }
            case WAIT_PASSED, BOUND_PASSED -> {
                String job = command.get("job").asText();
                yield Forms.ofPart(job, part) ? new Needs(Forms.instanceOf(job), job, false) : Needs.NOTHING;
            }
            // A time that comes Cancels the job of its step and moves the instance along a path of its version.
            case TIME_PASSED -> {
                String instance = command.get("instance").asText();
                yield Forms.ofPart(instance, part) ? new Needs(instance, null, true, true) : Needs.NOTHING;
            }
            // A go on reads the instance it names and the steps of its version; what more it needs, it asks for. A
            // cancel's reads only the chain from the first instance below that its cancel did not end.
            case GO_ON -> {
                String instance = command.get("instance").asText();
                JsonNode below = field(command, "below");
                yield !Forms.ofPart(instance, part) ? Needs.NOTHING
                        : below == null ? new Needs(instance, null, false, true)
                        : Forms.ofPart(below.asText(), part) ? Needs.more(List.of(), List.of(), List.of(), below.asText())
                        : Needs.NOTHING;
            }
            case LOAD -> {
                // Part one decides every load; one over the command limit is refused before its files are read.
                if (part != 1 || body.length > limits.command()) yield Needs.NOTHING;
                List<WorkflowReader.Read> files = new ArrayList<>();
                for (JsonNode file : command.get("files")) files.add(WorkflowReader.read(file.asText(), files.size() + 1));
                // A load that is refused for its workflows reads no version.
                List<String> workflows = new ArrayList<>();
                if (refusals(files).isEmpty()) {
                    for (WorkflowReader.Read file : files) workflows.add(((Workflow) file).name());
                }
                yield Needs.latest(workflows, files);
            }
            // A start that passes the checks before check 10 reads the latest version of its workflow on part one.
            case START -> before10(channel, command, body.length, limits) == null
                    ? Needs.latest(List.of(channel.name()), List.of()) : Needs.NOTHING;
        };
    }

    /** The first field of the command's kind that it carries out of its form, or null (check 1). */
    private static String broken(Kind kind, JsonNode command) {
        JsonNode request = field(command, "requestId");
        JsonNode data = field(command, "data");
        JsonNode key = field(command, "correlationKey");
        JsonNode instance = field(command, "instance");
        JsonNode step = field(command, "step");
        JsonNode job = field(command, "job");
        JsonNode tryNumber = field(command, "try");
        JsonNode text = field(command, "failureText");
        JsonNode left = field(command, "triesLeft");
        JsonNode wait = field(command, "wait");
        JsonNode code = field(command, "errorCode");
        JsonNode detail = field(command, "errorDetail");
        JsonNode revision = field(command, "revision");
        JsonNode start = field(command, "start");
        JsonNode files = field(command, "files");
        String reference = !form(instance, Forms.INSTANCE) ? "instance"
                : step != null && !(step.isTextual() && !step.asText().isEmpty()) ? "step"
                : !form(job, Forms.JOB) ? "job" : null;
        String report = reference != null ? reference
                : tryNumber != null && !(tryNumber.isIntegralNumber() && tryNumber.bigIntegerValue().signum() > 0) ? "try" : null;
        return switch (kind) {
            case START -> request != null && !request.isTextual() ? "requestId"
                    : data != null && !Forms.dataMap(data) ? "data"
                    : key != null && !key.isTextual() ? "correlationKey" : null;
            case RETRY, RESTRICT, LIFT, CANCEL -> !form(instance, Forms.INSTANCE) ? "instance" : null;
            case TAKE, WORKING -> reference;
            case DONE -> report != null ? report : data != null && !Forms.dataMap(data) ? "data" : null;
            case FAILURE -> report != null ? report
                    : text != null && !text.isTextual() ? "failureText"
                    : left != null && !(left.isIntegralNumber() && left.bigIntegerValue().signum() >= 0) ? "triesLeft"
                    : wait != null && !(wait.isTextual() && Forms.duration(wait.asText())) ? "wait"
                    : null;
            case ERROR -> report != null ? report
                    : code != null && !(code.isTextual() && !code.asText().isEmpty()) ? "errorCode"
                    : detail != null && !detail.isTextual() ? "errorDetail"
                    : data != null && !Forms.dataMap(data) ? "data" : null;
            case WAIT_PASSED, BOUND_PASSED -> !form(job, Forms.JOB) ? "job"
                    : revision != null && !(revision.isIntegralNumber() && revision.asLong() >= 1) ? "revision" : null;
            case TIME_PASSED -> !form(instance, Forms.INSTANCE) ? "instance"
                    : start != null && !(start.isIntegralNumber() && start.asLong() >= 1) ? "start" : null;
            case GO_ON -> !form(instance, Forms.INSTANCE) ? "instance"
                    : revision != null && !(revision.isIntegralNumber() && revision.asLong() >= 1) ? "revision"
                    : !form(field(command, "below"), Forms.INSTANCE) ? "below" : null;
            case LOAD -> files != null && !files(files) ? "files" : null;
        };
    }

    /** A load's files in their form: a list of texts, none empty. */
    private static boolean files(JsonNode files) {
        if (!files.isArray()) return false;
        for (JsonNode file : files) {
            if (!file.isTextual() || file.asText().isEmpty()) return false;
        }
        return true;
    }

    /** Whether a field carried is an identity of its form; a field not carried is check 3's. */
    private static boolean form(JsonNode identity, java.util.regex.Pattern pattern) {
        return identity == null || identity.isTextual() && pattern.matcher(identity.asText()).matches();
    }

    /** The first field the command's kind needs that it does not carry, or null (check 3); a start's is the start's own. */
    private static String missing(Kind kind, JsonNode command) {
        String reference = field(command, "instance") == null ? "instance" : field(command, "step") == null ? "step"
                : field(command, "job") == null ? "job" : null;
        String report = reference != null ? reference : field(command, "try") == null ? "try" : null;
        return switch (kind) {
            case START -> null;
            case RETRY, RESTRICT, LIFT, CANCEL -> field(command, "instance") == null ? "instance" : null;
            case TAKE, WORKING -> reference;
            case DONE, FAILURE -> report;
            case ERROR -> report != null ? report : field(command, "errorCode") == null ? "errorCode" : null;
            case WAIT_PASSED, BOUND_PASSED -> field(command, "job") == null ? "job"
                    : field(command, "revision") == null ? "revision" : null;
            case TIME_PASSED -> field(command, "instance") == null ? "instance"
                    : field(command, "start") == null ? "start" : null;
            case GO_ON -> field(command, "instance") == null ? "instance"
                    : field(command, "revision") == null ? "revision" : null;
            case LOAD -> field(command, "files") == null || command.get("files").isEmpty() ? "workflow file" : null;
        };
    }

    /** A refusal's code and reason. */
    private record Refusal(String code, String reason) {
    }

    /** The start's checks 3 to 9, in their order, which need no read: the first that fails, or null. */
    private static Refusal before10(Channel channel, JsonNode command, int size, Decision.Limits limits) {
        JsonNode request = field(command, "requestId");
        JsonNode data = field(command, "data");
        JsonNode key = field(command, "correlationKey");
        // 3. It carries a request identity.
        if (request == null) return new Refusal("VAL_REQUEST_TOKEN_REQUIRED", "The start carries no request identity");
        // 4. The request identity is usable.
        if (!Forms.REQUEST.matcher(request.asText()).matches()) {
            return new Refusal("VAL_UNSAFE_REQUEST_TOKEN", "The request identity is not 1 to 256 letters, digits, "
                    + "'/', '_', '=', '.' or '-'");
        }
        // 5. It names a workflow, whose name keeps the name rule.
        String workflow = channel.name();
        if (workflow == null) return new Refusal("BUS_UNKNOWN_PROCESS", "The start names no workflow");
        if (workflow.length() > Forms.NAME || !Forms.WORKFLOW.matcher(workflow).matches()) {
            return new Refusal("BUS_UNKNOWN_PROCESS", "The workflow's name breaks the name rule, so no workflow of "
                    + "that name is loaded");
        }
        // 6. The correlation key is within its limit, counted in characters.
        if (key != null && key.asText().codePointCount(0, key.asText().length()) > limits.correlationKey()) {
            return new Refusal("VAL_CORRELATION_KEY_TOO_LONG", "The correlation key is over the correlation key limit "
                    + "of " + limits.correlationKey() + " characters");
        }
        // 7 and 8. Every data item's name keeps the name rule, and every value is of a type the product carries, in its form.
        Refusal unusable = items(data == null ? JSON.createObjectNode() : data);
        if (unusable != null) return unusable;
        // 9. The command is within the command limit.
        if (size > limits.command()) {
            return new Refusal(TOO_LARGE, "The start is over the command limit of " + limits.command() + " bytes");
        }
        return null;
    }

    /**
     * The start's checks after the first two, in their order, the first that fails giving the refusal; then the instance,
     * bound to the latest version of its workflow and standing at its first step.
     */
    private static Decision start(Made made, Channel channel, JsonNode command, int size, Decision.Limits limits,
                                  Found found, Steps steps) {
        Refusal refusal = before10(channel, command, size, limits);
        if (refusal != null) return made.refused(refusal.code(), refusal.reason());
        String workflow = channel.name();
        // 10. The workflow is loaded: it has a latest version, which part one wrote.
        if (!found.latest().containsKey(workflow)) {
            return made.refused("BUS_UNKNOWN_PROCESS", "No version of the workflow is loaded");
        }
        Version version = found.latest().get(workflow);
        if (version == null) throw new IllegalStateException("The workflow's latest version could not be read");
        JsonNode data = field(command, "data");
        JsonNode key = field(command, "correlationKey");
        JsonNode items = data == null ? JSON.createObjectNode() : data;
        // 11. The new instance's data is within the instance limit, and its record within the largest record.
        if (over(items, limits.instance())) {
            return made.refused("VAL_VARIABLE_MAP_TOO_LARGE", "The instance's data would be over the instance limit of "
                    + limits.instance() + " bytes");
        }
        Moves moves = new Moves(made, found, steps, limits);
        String id = moves.newInstance();
        Step first = version.first();
        ObjectNode instance = JSON.createObjectNode().put("kind", "instance").put("id", id).put("workflow", workflow)
                .put("version", version.number).put("step", first.id()).put("state", "ACTIVE")
                .put("revision", made.position);
        instance.set("data", items);
        if (key != null) instance.set("correlationKey", key);
        if (bytes(instance).length > limits.record()) {
            return made.refused(TOO_LARGE, "The instance would be over the largest record the broker takes, "
                    + limits.record() + " bytes");
        }
        // The identity before the name, so that the instance is read by its identity alone.
        moves.track("rec." + made.part + ".inst." + id + "." + workflow, instance);
        moves.enter(instance, version, first);
        return made.carriedOut(outcome -> outcome.put("instance", id));
    }

    /**
     * A refusal for the first data item whose name breaks the name rule, then for the first whose value is of a type
     * the product does not carry or is not in its type's form; null when every item is usable. The reason names a
     * Camunda 7 type and what to send instead, or the item, its name cut, and the form; it holds no value, and a
     * refusal's outcome stays small whatever the command holds.
     */
    private static Refusal items(JsonNode items) {
        for (var names = items.fieldNames(); names.hasNext(); ) {
            if (!Forms.ITEM.matcher(names.next()).matches()) {
                return new Refusal("VAL_DATA_NAME_INVALID", "A data item's name is empty, or holds a control character "
                        + "or a character outside the Basic Multilingual Plane");
            }
        }
        for (var all = items.fields(); all.hasNext(); ) {
            var named = all.next();
            JsonNode item = named.getValue();
            String type = item.get("type").asText();
            if (!Forms.TYPES.contains(type)) {
                String instead = Forms.INSTEAD.get(type);
                return new Refusal("VAL_VARIABLE_TYPE_UNSUPPORTED", instead == null
                        ? "A data item is of a type the product does not carry; send String, Long, Double, Boolean, "
                                + "Date, Json, Bytes or Null"
                        : "A data item is of type " + type + ", which the product does not carry; send it as " + instead);
            }
            String form = Forms.unlike(type, item.get("value"));
            if (form != null) {
                return new Refusal("VAL_VARIABLE_TYPE_UNSUPPORTED", "The data item " + Forms.cut(named.getKey(), Forms.NAME)
                        + " is of type " + type + ", and its value is not " + form + (type.equals("Null") ? "" : " or null"));
            }
        }
        return null;
    }

    /**
     * A load: the load's last check of the command, then each workflow's checks, then each workflow's version. The files are those the workflow reader read for {@link #needs}, once;
     * the latest versions are those the part processor read.
     */
    private static Decision load(Made made, JsonNode command, int size, Decision.Limits limits, Found found) {
        // 4. The load is within the command limit.
        if (size > limits.command()) {
            return made.refused(TOO_LARGE, "The load is over the command limit of " + limits.command() + " bytes");
        }
        try {
            JsonNode texts = command.get("files");
            List<WorkflowReader.Read> files = found.files();
            if (files.size() != texts.size()) throw new IllegalStateException("The load's files were not read");
            // Whole or not at all: each refused workflow is named, with the first check it fails.
            List<WorkflowReader.Refused> refusals = refusals(files);
            if (!refusals.isEmpty()) return made.refused(refusals);
            ArrayNode versions = JSON.createArrayNode();
            Map<String, Long> numbers = new HashMap<>();
            List<Integer> created = new ArrayList<>();
            for (int k = 0; k < files.size(); k++) {
                Workflow workflow = (Workflow) files.get(k);
                if (found.latest().containsKey(workflow.name()) && found.latest().get(workflow.name()) == null) {
                    throw new IllegalStateException("The workflow's latest version could not be read");
                }
                Version latest = found.latest().get(workflow.name());
                // The latest version's content again makes no version; other content makes the next.
                boolean same = latest != null && latest.bpmn.equals(texts.get(k).asText());
                long number = same ? latest.number : latest == null ? 1 : latest.number + 1;
                if (!same) created.add(k);
                numbers.put(workflow.name(), number);
                versions.addObject().put("workflow", workflow.name()).put("version", number);
            }
            // The versions, the outcome and the head are one atomic batch.
            if (created.size() + 2 > Decision.BATCH_RECORDS) {
                return made.refused(TOO_LARGE, "The load would make " + created.size() + " versions, which with its "
                        + "outcome and the part's head are more records than one atomic write of the broker takes, "
                        + Decision.BATCH_RECORDS + "; load fewer workflows at once");
            }
            for (int k : created) {
                Workflow workflow = loaded((Workflow) files.get(k), numbers);
                long number = numbers.get(workflow.name());
                made.write(Version.subject(workflow.name(), number),
                        Version.record(workflow, number, made.position, texts.get(k).asText()));
            }
            return made.carriedOut(outcome -> outcome.set("versions", versions));
        } catch (RuntimeException e) {
            return made.refused(UNFORESEEN, "The engine met an error it did not foresee while deciding the load");
        }
    }

    /**
     * The workflow with each call for the version loaded together with it naming the number this load gives the
     * called workflow, which the load's checks make sure it carries.
     */
    private static Workflow loaded(Workflow workflow, Map<String, Long> numbers) {
        List<Step> steps = new ArrayList<>();
        for (Step step : workflow.steps()) {
            if (step.what() == Step.What.CALL && step.binding() == Step.Binding.LOAD) {
                Long number = numbers.get(step.workflow());
                if (number == null) throw new IllegalStateException("The load does not carry the called workflow");
                step = step.numbered(number);
            }
            steps.add(step);
        }
        return new Workflow(workflow.name(), steps);
    }

    /**
     * The refusal of each workflow of a load, in the order of its files: its reading as the workflow reader found
     * it, then its own checks, then its calls', each workflow refused by the first it fails.
     */
    private static List<WorkflowReader.Refused> refusals(List<WorkflowReader.Read> files) {
        Set<String> carried = new HashSet<>();
        for (WorkflowReader.Read file : files) {
            String name = file instanceof Workflow workflow ? workflow.name() : ((WorkflowReader.Refused) file).workflow();
            if (name != null) carried.add(name);
        }
        Set<String> named = new HashSet<>();
        List<WorkflowReader.Refused> refusals = new ArrayList<>();
        for (int k = 0; k < files.size(); k++) {
            if (files.get(k) instanceof WorkflowReader.Refused refused) {
                refusals.add(refused);
                if (refused.workflow() != null) named.add(refused.workflow());
                continue;
            }
            Workflow workflow = (Workflow) files.get(k);
            if (!named.add(workflow.name())) {
                refusals.add(new WorkflowReader.Refused(workflow.name(), "VAL_UNIT_DUPLICATE_PROCESS", "The load "
                        + "carries workflow " + workflow.name() + " again in its file " + (k + 1) + "; send one copy"));
                continue;
            }
            for (Step step : workflow.steps()) {
                if (step.what() == Step.What.CALL && step.binding() == Step.Binding.LOAD
                        && !carried.contains(step.workflow())) {
                    refusals.add(new WorkflowReader.Refused(workflow.name(), "VAL_UNIT_CALLEE_MISSING", "The "
                            + "callActivity " + step.id() + " of workflow " + workflow.name() + " asks for the version "
                            + "of workflow " + step.workflow() + " loaded together with it, and the load does not carry "
                            + "it; add workflow " + step.workflow() + " to the load"));
                    break;
                }
            }
        }
        return refusals;
    }

    /**
     * A take, still working, done, failure or business error: the worker command's checks 4 to 10, then the job's states.
     * The instance and the job are those the part processor read.
     */
    private static Decision worker(Made made, Channel channel, JsonNode command, int size, Decision.Limits limits,
                                   Found found, Steps steps) {
        Kind kind = channel.kind();
        String id = command.get("instance").asText();
        String jobId = command.get("job").asText();
        // 4. The instance it names is known.
        if (!Forms.ofPart(id, made.part) || found.instance() == null) {
            return made.refused(NOT_FOUND, "The instance is not known");
        }
        Instance instance = Instance.read(found.instance().subject(), found.instance().data());
        if (instance == null) {
            return faulted(made, found.instance().subject(), null, "The engine could not read the instance's record");
        }
        // 5. The job it names is known.
        if (!Forms.ofPart(jobId, made.part) || found.job() == null) return made.refused(NOT_FOUND, "The job is not known");
        Job job = Job.read(found.job().subject(), found.job().data());
        if (job == null) return faulted(made, instance.subject, instance, "The engine could not read the job's record");
        // 6. The job is of the instance and the step the command names.
        if (!job.instance().equals(id) || !job.step().equals(command.get("step").asText())) {
            return made.refused("VAL_JOB_KEY_INCONSISTENT", "The job is not of the instance and step the command names");
        }
        // 7. The job is of the type the channel names.
        if (!job.type().equals(channel.name())) {
            return made.refused(MISMATCH, "The job is not of the type the command's channel names");
        }
        try {
            // 8. The instance's state allows it.
            String state = instance.state();
            if (state.equals("RESTRICTED") && kind != Kind.WORKING) return made.refused(RESTRICTED, "The instance is restricted");
            if (!state.equals("ACTIVE") && !state.equals("RESTRICTED")) {
                return made.refused(INVALID_STATE, "The instance is " + named(state));
            }
            // 9. The job's state and try allow it.
            boolean allowed = switch (kind) {
                case TAKE -> job.state().equals("WAITING");
                case WORKING -> job.state().equals("IN_PROCESSING");
                default -> job.state().equals("WAITING") || job.state().equals("IN_PROCESSING");
            };
            if (!allowed) return made.refused(INVALID_STATE, "The job is " + named(job.state()));
            if (command.has("try") && kind != Kind.TAKE && kind != Kind.WORKING
                    && (!command.get("try").canConvertToLong() || command.get("try").asLong() != job.tryNumber())) {
                return made.refused(INVALID_STATE, "The report is not for the job's try");
            }
            // 10. The command and, for a done or a business error, its data and the instance after it, within the
            // limits; a business error's instance after it is measured once an event has caught the error.
            JsonNode result = field(command, "data");
            if ((kind == Kind.DONE || kind == Kind.ERROR) && result != null) {
                Refusal unusable = items(result);
                if (unusable != null) return made.refused(unusable.code(), unusable.reason());
            }
            if (size > limits.command()) {
                return made.refused(TOO_LARGE, "The command is over the command limit of " + limits.command() + " bytes");
            }
            ObjectNode next = made.next(instance);
            switch (kind) {
                case TAKE -> made.write(job.subject, bytes(job.next(made.position).put("state", "IN_PROCESSING")));
                // Written again: the work bound runs from this decision.
                case WORKING -> made.write(job.subject, bytes(job.next(made.position)));
                case DONE -> {
                    Version version = steps.bound(instance.workflow(), instance.version());
                    sameStep(instance, version);
                    Step at = version.at(instance.step());
                    Step then = version.after(instance.step());
                    if (then == null) throw new IllegalStateException("The step has no next step in its version");
                    ObjectNode data = ((ObjectNode) next.get("data"));
                    Worked worked = outputs(version, at, result, job.data(), data, null);
                    if (worked.incident() != null) {
                        // The done counts, and nothing of its result is written: the worker's job is tried again.
                        incident(made, instance.subject, next, job.subject, job.next(made.position), worked.incident());
                        break;
                    }
                    data.setAll(worked.items());
                    if (over(data, limits.instance())) {
                        return made.refused("VAL_VARIABLE_MAP_TOO_LARGE", "The instance's data would be over the "
                                + "instance limit of " + limits.instance() + " bytes");
                    }
                    next.remove("time");
                    Moves moves = new Moves(made, found, steps, limits);
                    moves.track(instance.subject, next);
                    // The instance before its job, as it leaves its step; then it stands at the next one.
                    made.instance(instance.subject, next);
                    made.write(job.subject, bytes(job.next(made.position).put("state", "DONE")));
                    moves.enter(next, version, then);
                }
                case FAILURE -> {
                    JsonNode asked = field(command, "triesLeft");
                    int left = Math.max(0, job.triesLeft() - 1);
                    // More tries than an int holds are more than are left.
                    if (asked != null && asked.canConvertToInt()) left = Math.min(left, asked.asInt());
                    if (left >= 1) {
                        // The workflow's wait, or the failure's when it is shorter; never a longer one.
                        Version version = steps.bound(instance.workflow(), instance.version());
                        sameStep(instance, version);
                        Duration wait = task(version, instance.step()).waitTime();
                        JsonNode shorter = field(command, "wait");
                        if (shorter != null && Duration.parse(shorter.asText()).compareTo(wait) < 0) {
                            wait = Duration.parse(shorter.asText());
                        }
                        made.write(job.subject, bytes(job.next(made.position).put("state", "RETRY_WAITING")
                                .put("triesLeft", left).put("wait", wait.toString())));
                    } else {
                        ObjectNode incident = JSON.createObjectNode().put("code", "BUS_RETRIES_EXHAUSTED")
                                .put("reason", exhausted(job.step()));
                        JsonNode text = field(command, "failureText");
                        if (text != null) incident.put("failureText", Forms.cut(text.asText(), limits.failureText()));
                        incident(made, instance.subject, next, job.subject,
                                job.next(made.position).put("triesLeft", 0), incident);
                    }
                }
                case ERROR -> {
                    Version version = steps.bound(instance.workflow(), instance.version());
                    sameStep(instance, version);
                    Step at = task(version, instance.step());
                    ObjectNode error = JSON.createObjectNode().put("errorCode", command.get("errorCode").asText());
                    JsonNode detail = field(command, "errorDetail");
                    if (detail != null) error.put("errorDetail", detail.asText());
                    Moves moves = new Moves(made, found, steps, limits);
                    moves.track(instance.subject, next);
                    ObjectNode data = ((ObjectNode) next.get("data"));
                    Step.Catch event = Version.catching(at, error.get("errorCode").asText());
                    if (event == null) {
                        // No event of the job's task catches: the error is asked at the call steps above, the worker's
                        // data in its instance. A catch there ends the instance; with none, or with one not made, the
                        // job is Incident and keeps the error, or the report is refused. No try is spent.
                        ObjectNode with = JSON.createObjectNode();
                        with.setAll(data);
                        with.setAll(taken(at, result));
                        Moves.Thrown thrown = moves.thrown(next, with, error, error, job, unhandled(job.step()));
                        if (thrown.ownOverLimit()) {
                            return made.refused("VAL_VARIABLE_MAP_TOO_LARGE", "The instance's data would be over the "
                                    + "instance limit of " + limits.instance() + " bytes");
                        }
                        if (thrown.incident() != null) {
                            incident(made, instance.subject, next, job.subject, job.next(made.position),
                                    thrown.incident());
                        }
                        break;
                    }
                    // What the catch would write, worked out before anything is written: the worker's data, the code
                    // and the detail over it, then the task's outputs.
                    Worked worked = outputs(version, at, result, job.data(), data, caught(event, error));
                    if (worked.incident() != null) {
                        // The business error counts, and nothing of the catch is written: the incident keeps the error.
                        incident(made, instance.subject, next, job.subject, job.next(made.position),
                                worked.incident().setAll(error));
                        break;
                    }
                    data.setAll(worked.items());
                    if (over(data, limits.instance())) {
                        return made.refused("VAL_VARIABLE_MAP_TOO_LARGE", "The instance's data would be over the "
                                + "instance limit of " + limits.instance() + " bytes");
                    }
                    next.remove("time");
                    // The instance before its job, as it leaves its step along the event's path.
                    made.instance(instance.subject, next);
                    ObjectNode caught = job.next(made.position).put("state", "ERROR_CAUGHT");
                    caught.set("error", error);
                    made.write(job.subject, bytes(caught));
                    moves.enter(next, version, version.at(event.to()));
                }
                default -> throw new IllegalArgumentException(kind.token);
            }
            return made.carriedOut(outcome -> {
            });
        } catch (More more) {
            return Decision.needing(more.needs);
        } catch (RuntimeException e) {
            return faulted(made, instance.subject, instance, "The engine met an error it did not foresee while "
                    + "deciding for the instance");
        }
    }

    private static Step task(Version version, String step) {
        Step at = version.at(step);
        if (at == null || at.what() != Step.What.TASK) throw new IllegalStateException("The step is no task of its version");
        return at;
    }

    /** The bytes the JSON null takes. */
    private static final int NULL = 4;

    /** What a task's parameters give: the data items worked out, and the incident of the first that gives none, or null. */
    private record Worked(ObjectNode items, ObjectNode incident) {
    }

    /**
     * A job's data: its instance's, with its task's inputs over it, each worked out on the instance's data in the order
     * of the file, a later one of a name winning. It stops at the first that gives no value or takes the data over the
     * instance limit, with the incident that names it and the data so far.
     */
    private static Worked inputs(Version version, Step task, JsonNode data, Decision.Limits limits) {
        ObjectNode items = data.deepCopy();
        if (task.inputs().isEmpty()) return new Worked(items, null);
        // The size is kept beside the items, and each value is measured once, however many inputs give it or replace it:
        // neither the items nor a large one among them is written out at each input.
        long size = bytes(items).length;
        Map<JsonNode, Integer> values = new IdentityHashMap<>();
        Map<String, Integer> written = new HashMap<>();
        for (Step.Parameter input : task.inputs()) {
            Result result = WorkOut.of(version.node(input.body()), name -> value(data.get(name)));
            if (result instanceof NoValue none) {
                return new Worked(items, noValue("input", input, task, none));
            }
            ObjectNode item = item((Value) result);
            JsonNode before = items.get(input.name());
            int takes = values.computeIfAbsent(item.get("value"), value -> bytes(value).length)
                    + bytes(item(new Value(item.get("type").asText(), NullNode.getInstance()))).length - NULL;
            long grown = before != null
                    ? takes - written.computeIfAbsent(input.name(), name -> bytes(before).length)
                    : bytes(TextNode.valueOf(input.name())).length + 1L + takes + (items.isEmpty() ? 0 : 1);
            if (size + grown > limits.instance()) {
                return new Worked(items, JSON.createObjectNode().put("code", "VAL_VARIABLE_MAP_TOO_LARGE")
                        .put("reason", "The input " + input.name() + " of step " + task.id() + " would take its job's data "
                                + "over the instance limit of " + limits.instance() + " bytes").put("input", input.name()));
            }
            size += grown;
            written.put(input.name(), takes);
            items.set(input.name(), item);
        }
        return new Worked(items, null);
    }

    /**
     * What a done writes into the instance's data: each item of its result but one named as an input, then the task's
     * outputs, each worked out in the order of the file; or the incident of the first that gives no value. In an
     * output, the name of one of the task's inputs gives the result's item of that name when the worker returned one,
     * and the input otherwise; any other name gives the output written before it under that name, then the result's
     * item, then the instance's. For a business error an event of the task catches, {@code caught} holds the error's
     * code and detail under the event's items: they are written over the result's items of their names, and a name of
     * no input reads them before the result's item.
     */
    private static Worked outputs(Version version, Step task, JsonNode result, JsonNode job, JsonNode data,
                                  ObjectNode caught) {
        Set<String> inputs = new HashSet<>();
        for (Step.Parameter input : task.inputs()) inputs.add(input.name());
        ObjectNode items = taken(task, result);
        if (caught != null) items.setAll(caught);
        // The items hold the result but its inputs' names, a caught error's code and detail and each output so far over
        // it: what a name of no input reads before the instance's data.
        for (Step.Parameter output : task.outputs()) {
            Result worked = WorkOut.of(version.node(output.body()), name -> value(
                    inputs.contains(name) ? result != null && result.has(name) ? result.get(name) : job.get(name)
                            : items.has(name) ? items.get(name) : data.get(name)));
            if (worked instanceof NoValue none) return new Worked(null, noValue("output", output, task, none));
            items.set(output.name(), item((Value) worked));
        }
        return new Worked(items, null);
    }

    /** What an instance takes of its job's result: each item but one named as an input of the task. */
    private static ObjectNode taken(Step task, JsonNode result) {
        Set<String> inputs = new HashSet<>();
        for (Step.Parameter input : task.inputs()) inputs.add(input.name());
        ObjectNode items = JSON.createObjectNode();
        if (result != null) {
            result.fields().forEachRemaining(item -> {
                if (!inputs.contains(item.getKey())) items.set(item.getKey(), item.getValue());
            });
        }
        return items;
    }

    /**
     * Whether data, as the engine writes it, is over {@code limit} bytes. It is measured item by item and no further than
     * the limit, so that data which names one large item many times is never written out to be refused.
     */
    private static boolean over(JsonNode data, int limit) {
        // The braces, and a comma before every item but the first.
        long size = 1 + (data.isEmpty() ? 1 : 0);
        for (var items = data.fields(); items.hasNext() && size <= limit; ) {
            var item = items.next();
            size += 1 + named(item.getKey(), item.getValue());
        }
        return size > limit;
    }

    /** The bytes an item takes in its data under its name, without the comma before it. */
    private static long named(String name, JsonNode item) {
        return bytes(TextNode.valueOf(name)).length + 1L + bytes(item).length;
    }

    /** What a step's times give: the time its instance carries, null when it has none, or the incident of one not usable. */
    private record Times(ObjectNode first, ObjectNode incident) {
    }

    /**
     * Works out the times of {@code step}, a timer event's own or a task's or a call's deadlines, in the order of the
     * file: the one due first, and of equal ones the first; or the incident of the first that is not usable. A duration
     * runs from the moment the decision is made at, which it asks for when it was not given it.
     */
    private static Times times(Made made, Step step, JsonNode data, Found found) {
        List<Step.Deadline> times = step.what() == Step.What.TIMER
                ? List.of(new Step.Deadline(step.id(), step.time(), step.next())) : step.deadlines();
        String event = null;
        Instant due = null;
        for (Step.Deadline each : times) {
            if (each.time().place() == TimerTime.Place.DURATION && found.moment() == null) {
                throw new More(Needs.theMoment());
            }
            switch (each.time().from(found.moment(), name -> value(data.get(name)))) {
                case NoValue none -> {
                    return new Times(null, notUsable(each.event(), each.time(), none));
                }
                case TimerTime.At at -> {
                    if (due != null && !at.instant().isBefore(due)) continue;
                    event = each.event();
                    due = at.instant();
                }
            }
        }
        return new Times(due == null ? null : JSON.createObjectNode().put("event", event).put("due", due.toString())
                .put("start", made.position), null);
    }

    private static ObjectNode notUsable(String event, TimerTime time, NoValue none) {
        ObjectNode incident = JSON.createObjectNode().put("code", "BUS_TIMER_NO_VALUE")
                .put("reason", "The timer event " + event + " gave no usable time; "
                        + (time.expression() ? "its expression " : "it ") + none.what()).put("timer", event);
        return time.expression() ? incident.put("expression", time.text()) : incident;
    }

    /** An instance's time is of its step in its version: the timer event it stands at, or a deadline of the step. */
    private static void sameStep(Instance instance, Version version) {
        if (instance.time() == null) return;
        Step at = version.at(instance.step());
        String event = instance.time().get("event").asText();
        boolean has = at != null && (at.what() == Step.What.TIMER ? at.id().equals(event)
                : at.deadlines().stream().anyMatch(deadline -> deadline.event().equals(event)));
        if (!has) throw new IllegalStateException("The instance's time is of an event its step does not have");
    }

    private static ObjectNode noValue(String kind, Step.Parameter parameter, Step task, NoValue none) {
        return JSON.createObjectNode().put("code", "BUS_PARAMETER_NO_VALUE")
                .put("reason", "The " + kind + " " + parameter.name() + " of step " + task.id() + " gave no value: it "
                        + none.what())
                .put(kind, parameter.name()).put("expression", parameter.body());
    }

    /** A data item as an expression reads it, missing when the data does not hold it. */
    private static Value value(JsonNode item) {
        return item == null ? Value.MISSING : new Value(item.get("type").asText(), item.get("value"));
    }

    private static ObjectNode item(Value value) {
        ObjectNode item = JSON.createObjectNode().put("type", value.carried().type());
        item.set("value", value.carried().value());
        return item;
    }

    /**
     * What a catch writes of its error into the instance of {@code event}: the code, as text, under the event's code
     * item, then the detail, as text, or the null with no type when the error has none, under its detail item; an
     * event that names no item writes neither.
     */
    private static ObjectNode caught(Step.Catch event, JsonNode error) {
        ObjectNode items = JSON.createObjectNode();
        if (event.codeItem() != null) items.set(event.codeItem(), item(Value.text(error.get("errorCode").asText())));
        if (event.detailItem() != null) {
            items.set(event.detailItem(), item(error.has("errorDetail") ? Value.text(error.get("errorDetail").asText())
                    : Value.NULL));
        }
        return items;
    }

    private static String exhausted(String step) {
        return "The failure spent the last try of step " + step;
    }

    private static String unhandled(String step) {
        return "The worker reported a business error that step " + step + " gives no path for";
    }

    /** Why a calling instance past the most call steps an error's search asks was not asked: the longest such words. */
    private static final String PAST_THE_CALLS_ASKED = "is more than " + Moves.CALLS_ASKED + " calls above the instance "
            + "the error arose in";

    /** The words an incident's reason gains when the search stopped at the calling instance {@code id}, and why. */
    private static String notAsked(String id, String why) {
        return "; the calling instance " + id + " was not asked: it " + why;
    }

    /**
     * The largest record a decision writes, a job in Incident: its own fields, with the longest
     * identities and job type, then the instance's data up to the instance limit, a failure text up to its limit with
     * each byte written as an escape of six, a business error up to the command limit, and the calling instance its
     * search did not ask, with the longest words its reason says of it. A step's id, which the
     * workflow gives, is not counted, nor a parameter's name and expression: a report whose record would not fit is refused when it is decided.
     */
    static long largestRecord(Decision.Limits limits) {
        String instance = Integer.MAX_VALUE + "-" + Long.MAX_VALUE + "-" + Long.MAX_VALUE;
        ObjectNode job = JSON.createObjectNode().put("kind", "job").put("id", instance + "-" + Long.MAX_VALUE)
                .put("instance", instance).put("workflow", "w".repeat(Forms.NAME)).put("version", Long.MAX_VALUE)
                .put("step", "").put("type", "\u0800".repeat(256))
                .put("try", Integer.MAX_VALUE).put("triesLeft", Integer.MAX_VALUE).put("state", "INCIDENT")
                .put("revision", Long.MAX_VALUE);
        job.putObject("data");
        job.putObject("incident").put("code", "BUS_UNHANDLED_BPMN_ERROR")
                .put("reason", unhandled("") + notAsked(instance, PAST_THE_CALLS_ASKED)).put("failureText", "").put("errorCode", "").put("errorDetail", "").put("notAsked", instance);
        return bytes(job).length + (long) limits.instance() + 6L * limits.failureText() + limits.command();
    }

    /** The {@code job} and its instance {@code next} with the incident of the step: the instance's names the job. */
    private static void incident(Made made, String subject, ObjectNode next, String jobSubject, ObjectNode job,
                                 ObjectNode incident) {
        made.raise(incident.get("code").asText(), Instance.id(subject), next.get("workflow").asText(),
                job.get("type").asText());
        next.set("incident", incident.deepCopy().put("job", job.get("id").asText()));
        made.instance(subject, next);
        job.put("state", "INCIDENT").set("incident", incident);
        made.write(jobSubject, bytes(job));
    }

    /**
     * A wait time passed or a work bound passed: the job is changed only while it is as the time keeper read it, at
     * the revision the command names.
     */
    private static Decision keeper(Made made, Kind kind, JsonNode command, int size, Decision.Limits limits, Found found) {
        String jobId = command.get("job").asText();
        // 4. The instance the job's identity names is known.
        if (!Forms.ofPart(jobId, made.part) || found.instance() == null) {
            return made.refused(NOT_FOUND, "The instance is not known");
        }
        Instance instance = Instance.read(found.instance().subject(), found.instance().data());
        if (instance == null) {
            return faulted(made, found.instance().subject(), null, "The engine could not read the instance's record");
        }
        // 5. The job is known.
        if (found.job() == null) return made.refused(NOT_FOUND, "The job is not known");
        Job job = Job.read(found.job().subject(), found.job().data());
        if (job == null) return faulted(made, instance.subject, instance, "The engine could not read the job's record");
        try {
            // 8. A Faulted instance's job does not change, and an ended instance's job is finished.
            if (instance.state().equals("FAULTED") || instance.ended()) {
                return made.refused(INVALID_STATE, "The instance is " + named(instance.state()));
            }
            // 9. No later decision changed the job, which is in the state the time passing changes.
            if (job.revision() != command.get("revision").asLong()) {
                return made.refused(INVALID_STATE, "A later decision changed the job");
            }
            String from = kind == Kind.WAIT_PASSED ? "RETRY_WAITING" : "IN_PROCESSING";
            if (!job.state().equals(from)) return made.refused(INVALID_STATE, "The job is " + named(job.state()));
            // 10. The command is within the command limit.
            if (size > limits.command()) {
                return made.refused(TOO_LARGE, "The command is over the command limit of " + limits.command() + " bytes");
            }
            ObjectNode waiting = job.next(made.position).put("state", "WAITING");
            // A new try begins when a Retry waiting job is Waiting again; a work bound begins none.
            if (kind == Kind.WAIT_PASSED) waiting.put("try", job.tryNumber() + 1);
            made.write(job.subject, bytes(waiting));
            return made.carriedOut(outcome -> {
            });
        } catch (RuntimeException e) {
            return faulted(made, instance.subject, instance, "The engine met an error it did not foresee while "
                    + "deciding for the instance");
        }
    }

    /**
     * A retry, restrict, lift or cancel: the command's checks 4, 8 and 10, then the instance's state. The instance
     * and its latest job are those the part processor read.
     */
    private static Decision operator(Made made, Kind kind, JsonNode command, int size, Decision.Limits limits,
                                     Found found, Steps steps) {
        // 4. The instance it names is known: of this part, and found.
        String id = command.get("instance").asText();
        if (!Forms.ofPart(id, made.part) || found.instance() == null) {
            return made.refused(NOT_FOUND, "The instance is not known");
        }
        Instance instance = Instance.read(found.instance().subject(), found.instance().data());
        if (instance == null) {
            return faulted(made, found.instance().subject(), null, "The engine could not read the instance's record");
        }
        try {
            // 8. The instance's state allows it.
            String state = instance.state();
            Decision refused = switch (kind) {
                case RETRY -> state.equals("RESTRICTED") ? made.refused(RESTRICTED, "The instance is restricted")
                        : !state.equals("ACTIVE") ? made.refused(INVALID_STATE, "The instance is " + named(state))
                        : !instance.hasIncident() ? made.refused(INVALID_STATE, "The instance's step has no incident")
                        : null;
                case RESTRICT -> state.equals("ACTIVE") ? null
                        : made.refused(INVALID_STATE, "The instance is " + named(state));
                case LIFT -> state.equals("RESTRICTED") ? null
                        : made.refused(INVALID_STATE, "The instance is " + named(state));
                case CANCEL -> instance.called() ? made.refused(INVALID_STATE, "Another instance called the instance; "
                        + "cancel the instance at its root")
                        : instance.ended() ? made.refused(INVALID_STATE, "The instance is " + named(state)) : null;
                default -> throw new IllegalArgumentException(kind.token);
            };
            if (refused != null) return refused;
            // 10. The command is within the command limit.
            if (size > limits.command()) {
                return made.refused(TOO_LARGE, "The command is over the command limit of " + limits.command() + " bytes");
            }
            Job job = found.job() == null ? null : Job.read(found.job().subject(), found.job().data());
            if (found.job() != null && job == null && kind != Kind.CANCEL) {
                return faulted(made, instance.subject, instance, "The engine could not read the record of the "
                        + "instance's job");
            }
            // The job of the step the instance stands at: its latest job, of that step, neither Done nor Cancelled. An
            // instance has at most one open job, so one Faulted from a record that could not be read, which
            // names no step, has its open job as its step's: a cancel of it Cancels that job.
            Job stepJob = job != null && job.open() && (instance.step() == null || job.step().equals(instance.step()))
                    ? job : null;
            ObjectNode next = made.next(instance);
            switch (kind) {
                case RETRY -> {
                    Version version = steps.bound(instance.workflow(), instance.version());
                    sameStep(instance, version);
                    Step at = version.at(instance.step());
                    next.remove("incident");
                    boolean noJob = stepJob == null && instance.hasTimerIncident();
                    if (at != null && (at.what() != Step.What.TASK || noJob)) {
                        // The call starts again, with the version it asks for, as a new called instance; a gateway's
                        // conditions, or a timer event's time, are worked out again, on the instance's data; and a task whose
                        // deadline was not usable when the instance reached it is issued its job.
                        Moves moves = new Moves(made, found, steps, limits);
                        moves.track(instance.subject, next);
                        moves.enter(next, version, at);
                        break;
                    }
                    // A service task's incident is on its job.
                    if (stepJob == null || !stepJob.state().equals("INCIDENT")) {
                        throw new IllegalStateException("The step's incident has no job in Incident");
                    }
                    Step task = task(version, instance.step());
                    ObjectNode waiting = stepJob.next(made.position);
                    waiting.remove("incident");
                    if (instance.hasInputIncident() || instance.hasTimerIncident()) {
                        // The job's inputs, which gave it no data to wait with, are worked out again.
                        Worked worked = inputs(version, task, next.get("data"), limits);
                        waiting.set("data", worked.items());
                        if (worked.incident() != null) {
                            incident(made, instance.subject, next, stepJob.subject, waiting, worked.incident());
                            break;
                        }
                        // The step has not started: its deadlines are worked out on what its inputs gave.
                        Times times = times(made, task, worked.items(), found);
                        if (times.incident() != null) {
                            incident(made, instance.subject, next, stepJob.subject, waiting, times.incident());
                            break;
                        }
                        if (times.first() != null) next.set("time", times.first());
                    }
                    made.instance(instance.subject, next);
                    made.write(stepJob.subject, bytes(waiting.put("state", "WAITING").put("try", stepJob.tryNumber() + 1)
                            .put("triesLeft", task.tries())));
                }
                case RESTRICT -> made.instance(instance.subject, next.put("state", "RESTRICTED"));
                case LIFT -> {
                    if (instance.timeHasCome()) {
                        // What the time would have done had the instance been Active when it came.
                        Version version = steps.bound(instance.workflow(), instance.version());
                        sameStep(instance, version);
                        Moves moves = new Moves(made, found, steps, limits);
                        moves.track(instance.subject, next.put("state", "ACTIVE"));
                        moves.come(next, version, stepJob);
                        break;
                    }
                    made.instance(instance.subject, next.put("state", "ACTIVE"));
                    if (stepJob != null && (stepJob.state().equals("WAITING") || stepJob.state().equals("IN_PROCESSING"))) {
                        made.write(stepJob.subject, bytes(stepJob.next(made.position).put("state", "WAITING")));
                    }
                    Version version = steps.version(instance.workflow(), instance.version());
                    if (version != null) sameStep(instance, version);
                    Step at = version == null ? null : version.at(instance.step());
                    Step after = version == null || at != null || instance.hasIncident() ? null
                            : version.afterEvent(instance.step());
                    if (at != null && at.what() == Step.What.CALL) {
                        Moves moves = new Moves(made, found, steps, limits);
                        moves.track(instance.subject, next);
                        moves.lift(next, at);
                    } else if (after != null) {
                        // An error event that caught, or a deadline that ended its call, with the instance restricted
                        // before its go on: the instance moves on along the event's path now.
                        Moves moves = new Moves(made, found, steps, limits);
                        moves.track(instance.subject, next);
                        moves.along(next, version, after);
                    }
                }
                case CANCEL -> {
                    made.instance(instance.subject, next.put("state", "TERMINATED"));
                    if (stepJob != null) made.write(stepJob.subject, bytes(stepJob.cancelled(made.position)));
                    // The unended instances it called, at any depth, end with it.
                    if (instance.calledInstance() != null) endBelow(made, id, instance.calledInstance(), found);
                }
                default -> throw new IllegalArgumentException(kind.token);
            }
            return made.carriedOut(outcome -> {
            });
        } catch (More more) {
            return Decision.needing(more.needs);
        } catch (RuntimeException e) {
            return faulted(made, instance.subject, instance, "The engine met an error it did not foresee while "
                    + "deciding for the instance");
        }
    }

    /**
     * A step's time has come: decided only while the instance is still at the start of the step the command names. An
     * Active instance leaves the step along the timer event's path; a Restricted one keeps its step and notes that the
     * time has come, for its lift to decide by.
     */
    private static Decision timePassed(Made made, JsonNode command, int size, Decision.Limits limits, Found found,
                                       Steps steps) {
        // 4. The instance it names is known.
        if (!Forms.ofPart(command.get("instance").asText(), made.part) || found.instance() == null) {
            return made.refused(NOT_FOUND, "The instance is not known");
        }
        Instance instance = Instance.read(found.instance().subject(), found.instance().data());
        if (instance == null) {
            return faulted(made, found.instance().subject(), null, "The engine could not read the instance's record");
        }
        try {
            // 9. The instance is still at that start of the step, whose time has not come before.
            String state = instance.state();
            if (!state.equals("ACTIVE") && !state.equals("RESTRICTED")) {
                return made.refused(INVALID_STATE, "The instance is " + named(state));
            }
            if (instance.time() == null || instance.time().get("start").asLong() != command.get("start").asLong()) {
                return made.refused(INVALID_STATE, "The instance has left that start of the step");
            }
            if (instance.timeHasCome()) return made.refused(INVALID_STATE, "The time has come already");
            // 10. The command is within the command limit.
            if (size > limits.command()) {
                return made.refused(TOO_LARGE, "The command is over the command limit of " + limits.command() + " bytes");
            }
            Version version = steps.bound(instance.workflow(), instance.version());
            sameStep(instance, version);
            Job job = found.job() == null ? null : Job.read(found.job().subject(), found.job().data());
            if (found.job() != null && job == null) {
                return faulted(made, instance.subject, instance, "The engine could not read the record of the "
                        + "instance's job");
            }
            ObjectNode next = made.next(instance);
            if (state.equals("RESTRICTED")) {
                ((ObjectNode) next.get("time")).put("come", true);
                made.instance(instance.subject, next);
            } else {
                Moves moves = new Moves(made, found, steps, limits);
                moves.track(instance.subject, next);
                moves.come(next, version, job != null && job.open() && job.step().equals(instance.step()) ? job : null);
            }
            return made.carriedOut(outcome -> {
            });
        } catch (More more) {
            return Decision.needing(more.needs);
        } catch (RuntimeException e) {
            return faulted(made, instance.subject, instance, "The engine met an error it did not foresee while "
                    + "deciding for the instance");
        }
    }

    /**
     * A go on: what the decision it names by its revision did not do, taken up at the instance it names, unless a later
     * decision changed that instance. An Active instance at a call with no
     * incident makes the call when none was made, and moves on from it when the call has ended, whose results the
     * decision that ended it gave it; an Active instance at an error event that caught, or at the deadline that ended
     * its call, moves on along the event's path; a go on of a cancel or a deadline ends the rest of the chain.
     */
    private static Decision goOn(Made made, JsonNode command, int size, Decision.Limits limits, Found found,
                                 Steps steps) {
        if (field(command, "below") != null) return goOnBelow(made, command, size, limits, found);
        // 4. The instance it names is known.
        if (!Forms.ofPart(command.get("instance").asText(), made.part) || found.instance() == null) {
            return made.refused(NOT_FOUND, "The instance is not known");
        }
        Instance instance = Instance.read(found.instance().subject(), found.instance().data());
        if (instance == null) {
            return faulted(made, found.instance().subject(), null, "The engine could not read the instance's record");
        }
        try {
            // 9. No later decision changed the instance.
            if (instance.revision() != command.get("revision").asLong()) {
                return made.refused(INVALID_STATE, "A later decision changed the instance");
            }
            // 10. The command is within the command limit.
            if (size > limits.command()) {
                return made.refused(TOO_LARGE, "The command is over the command limit of " + limits.command() + " bytes");
            }
            Moves moves = new Moves(made, found, steps, limits);
            ObjectNode next = made.next(instance);
            moves.track(instance.subject, next);
            if (!instance.state().equals("ACTIVE")) {
                return made.refused(INVALID_STATE, "The instance is " + named(instance.state()));
            }
            Version version = steps.version(instance.workflow(), instance.version());
            if (version == null) throw new IllegalStateException("The instance's version is not known");
            sameStep(instance, version);
            Step at = version.at(instance.step());
            Step after = at != null || instance.hasIncident() ? null : version.afterEvent(instance.step());
            if (after != null) {
                // An error event that caught, or a deadline that ended its call: on along the event's path.
                moves.along(next, version, after);
                return made.carriedOut(outcome -> {
                });
            }
            if (at == null || at.what() != Step.What.CALL || instance.hasIncident()) {
                return made.refused(INVALID_STATE, "The instance stands at no call to make or to move on from");
            }
            if (instance.calledInstance() == null) {
                moves.call(next, at);
            } else {
                // Its call has ended: the decision that ended it gave the instance its results and this go on, and no
                // decision changed the instance since, so the go on reads no instance that has ended.
                moves.moveOn(next, version, at);
            }
            return made.carriedOut(outcome -> {
            });
        } catch (More more) {
            return Decision.needing(more.needs);
        } catch (RuntimeException e) {
            return faulted(made, instance.subject, instance, "The engine met an error it did not foresee while "
                    + "deciding for the instance");
        }
    }

    /**
     * The go on of a cancel or of a call's deadline: ends the rest of the chain that decision left, from the first
     * instance it did not end. It reads no finished instance: the one it names, the last that decision
     * ended, is Terminated, which no later decision changes and an outside service may have removed.
     */
    private static Decision goOnBelow(Made made, JsonNode command, int size, Decision.Limits limits, Found found) {
        String above = command.get("instance").asText();
        String first = command.get("below").asText();
        // 4. The instances it names are of this part.
        if (!Forms.ofPart(above, made.part) || !Forms.ofPart(first, made.part)) {
            return made.refused(NOT_FOUND, "The instance is not known");
        }
        // 10. The command is within the command limit.
        if (size > limits.command()) {
            return made.refused(TOO_LARGE, "The command is over the command limit of " + limits.command() + " bytes");
        }
        try {
            if (!endBelow(made, above, first, found)) {
                return made.refused(INVALID_STATE, "No instance below the instance is left to end");
            }
            return made.carriedOut(outcome -> {
            });
        } catch (More more) {
            return Decision.needing(more.needs);
        } catch (RuntimeException e) {
            String reason = "The engine met an error it did not foresee while ending the instance";
            if (found.below().isEmpty()) return made.refused(UNFORESEEN, reason);
            Found.Read read = found.below().get(0).instance();
            return faulted(made, read.subject(), Instance.read(read.subject(), read.data()), reason);
        }
    }

    /**
     * Ends a chain that a cancel or a call's deadline ends, from {@code first}, an instance that {@code above} called, which this decision or an
     * earlier one ended: each unended one Terminated, as an Active one, and its open job Cancelled, as many
     * as one atomic batch holds with the outcome and the head; past it, a go on that names the last one ended
     * and the first left ends the rest. The chain ends at an instance that has ended or is not there.
     * True when it ended any.
     */
    private static boolean endBelow(Made made, String above, String first, Found found) {
        if (!first.equals(found.belowOf())) throw new More(Needs.more(List.of(), List.of(), List.of(), first));
        String last = above;
        boolean any = false;
        for (Found.Below below : found.below()) {
            Instance called = Instance.read(below.instance().subject(), below.instance().data());
            if (called != null && called.ended()) break;
            Job job = below.job() == null ? null : Job.read(below.job().subject(), below.job().data());
            // As at a cancel's own instance: one whose record cannot be read, or that is Faulted from such a record,
            // names no step, and has its open job as its step's.
            Job open = job != null && job.open()
                    && (called == null || called.step() == null || job.step().equals(called.step())) ? job : null;
            int writes = 1 + (open == null ? 0 : 1) + (called == null || called.time() == null ? 0 : 1);
            if (made.count() + writes + 2 > Decision.BATCH_RECORDS) {
                made.goOn(last, Instance.id(below.instance().subject()));
                return any;
            }
            ObjectNode node = called == null ? Instance.unreadable(below.instance().subject()) : made.next(called);
            made.instance(below.instance().subject(), node.put("state", "TERMINATED").put("revision", made.position));
            if (open != null) made.write(open.subject, bytes(open.cancelled(made.position)));
            any = true;
            // An instance whose record cannot be read names no instance it called.
            if (called == null) break;
            last = node.get("id").asText();
        }
        return any;
    }

    /**
     * The instance is Faulted, keeping what of it could be read, and the command refused: the
     * refusal changes nothing the command asked for; the fault is the engine's report of its own error.
     */
    private static Decision faulted(Made made, String subject, Instance instance, String reason) {
        made.clear();
        made.raise(UNFORESEEN, Instance.id(subject), Instance.workflow(subject), null);
        ObjectNode node = instance == null ? Instance.unreadable(subject) : made.next(instance);
        node.put("state", "FAULTED").put("revision", made.position);
        node.putObject("fault").put("code", UNFORESEEN).put("reason", reason);
        made.instance(subject, node);
        return made.refusedWriting(UNFORESEEN, reason + "; the instance is Faulted");
    }

    /**
     * The decision a command gets when the broker refused the records of its decision for good because of one of them:
     * an error the engine did not foresee. The instance the command names becomes
     * Faulted and the command is refused; a start or a load, which names none, is refused and makes nothing.
     */
    static Decision unwritable(int part, long position, String subject, Head head, Decision.Limits limits, Found found) {
        Channel channel = Channel.of(subject);
        Made made = new Made(part, position, channel.sender(), head, limits);
        String reason = "The broker refused the records of the decision for good because of one of them";
        Kind kind = channel.kind();
        if (kind == Kind.GO_ON && found.instance() == null && !found.below().isEmpty()) {
            // The go on of a cancel or a deadline decides for the first instance of the chain it ends.
            Found.Read first = found.below().get(0).instance();
            return faulted(made, first.subject(), Instance.read(first.subject(), first.data()), reason);
        }
        if (kind == null || kind == Kind.START || kind == Kind.LOAD || found.instance() == null) {
            return made.refused(UNFORESEEN, reason);
        }
        Instance instance = Instance.read(found.instance().subject(), found.instance().data());
        return faulted(made, found.instance().subject(), instance, reason);
    }

    /** A state as a reason names it. */
    private static String named(String state) {
        return state.charAt(0) + state.substring(1).toLowerCase(java.util.Locale.ROOT).replace('_', ' ');
    }

    /** A decision that needs a record it was not given: what to read, after which it is made again. */
    private static final class More extends RuntimeException {

        final transient Needs needs;

        More(Needs needs) {
            super(null, null, false, false);
            this.needs = needs;
        }
    }

    /**
     * The instances one decision moves, each as the decision leaves it, and what the decision may still do: one call,
     * and one calling instance moved on. What follows is asked for with a go on, so that a chain of
     * calls goes on one call at a time and no decision is larger than one atomic batch. A record the decision needs and
     * was not given is asked for once; one asked for and not found is taken as not there.
     */
    private static final class Moves {

        private final Made made;
        private final Found found;
        private final Steps steps;
        private final Decision.Limits limits;
        private final Map<String, ObjectNode> nodes = new HashMap<>();
        private final Map<String, String> subjects = new HashMap<>();
        private boolean call = true;
        private boolean caller = true;
        private int count;

        /** The most call steps an error is asked at above the instance it arose in. */
        private static final int CALLS_ASKED = 64;

        /**
         * What {@link #thrown} decided, one of three: the catch is made, with neither component; the catch would take
         * a business error's own instance over the instance limit, with nothing written; or the incident of the place
         * the error arose, with nothing written.
         */
        private record Thrown(boolean ownOverLimit, ObjectNode incident) {
            private static final Thrown CAUGHT = new Thrown(false, null);
            private static final Thrown OWN_INSTANCE_OVER_LIMIT = new Thrown(true, null);

            private static Thrown incident(ObjectNode incident) {
                return new Thrown(false, incident);
            }
        }

        /** A calling instance an error is asked at, as the decision holds it, and the call step it stands at. */
        private record Above(ObjectNode node, Step call) {
        }

        /**
         * What an error's search above its instance found: the calling instances asked, from the lowest up, and the
         * event of the last one's call step that catches; or no event, with the calling instance that was not asked
         * and why, when the search stopped at one.
         */
        private record Asked(List<Above> above, Step.Catch event, String notAsked, String why) {
        }

        Moves(Made made, Found found, Steps steps, Decision.Limits limits) {
            this.made = made;
            this.found = found;
            this.steps = steps;
            this.limits = limits;
        }

        /** The identity of the next instance the decision makes: its part, its position and its place, from 1. */
        String newInstance() {
            return made.part + "-" + made.position + "-" + ++count;
        }

        /** Takes {@code node} as the instance under {@code subject}, as the decision leaves it. */
        void track(String subject, ObjectNode node) {
            nodes.put(node.get("id").asText(), node);
            subjects.put(node.get("id").asText(), subject);
        }

        private void write(ObjectNode node) {
            made.instance(subjects.get(node.get("id").asText()), node);
        }

        /** The instance {@code id} as the decision leaves it, or as read; null when it is not found. */
        private ObjectNode node(String id) {
            ObjectNode node = nodes.get(id);
            if (node != null) return node;
            if (!found.instances().containsKey(id)) throw new More(Needs.more(List.of(), List.of(id), List.of(), null));
            Found.Read read = found.instances().get(id);
            if (read == null) return null;
            Instance instance = Instance.read(read.subject(), read.data());
            if (instance == null) throw new IllegalStateException("The record of an instance in the call cannot be read");
            ObjectNode next = made.next(instance);
            track(instance.subject, next);
            return next;
        }

        /** The version {@code number} of {@code workflow}, which an instance of the part stands in. */
        private Version version(String workflow, long number) {
            Version version = steps.version(workflow, number);
            if (version != null) return version;
            String subject = Version.subject(workflow, number);
            if (found.versions().contains(subject)) throw new IllegalStateException("The workflow version cannot be read");
            throw new More(Needs.more(List.of(), List.of(), List.of(subject), null));
        }

        /** The version a call starts, read on part one; null when none is loaded. */
        private Version called(Step call) {
            String workflow = call.workflow();
            if (call.binding() == Step.Binding.LATEST) {
                if (!found.latestRead().contains(workflow) && !found.latest().containsKey(workflow)) {
                    throw new More(Needs.more(List.of(workflow), List.of(), List.of(), null));
                }
                if (found.latest().containsKey(workflow) && found.latest().get(workflow) == null) {
                    throw new IllegalStateException("The workflow's latest version could not be read");
                }
                return found.latest().get(workflow);
            }
            Version version = steps.version(workflow, call.version());
            if (version != null) return version;
            String subject = Version.subject(workflow, call.version());
            if (!found.versions().contains(subject)) throw new More(Needs.more(List.of(), List.of(), List.of(subject), null));
            return null;
        }

        /**
         * The instance moves along its version's paths from {@code step}, which it has reached: through the gateways in
         * a row, each at most once, since a load refuses a loop of gateways only; a task issues its job, a call is made,
         * an end completes it.
         */
        void enter(ObjectNode node, Version version, Step step) {
            Step at = step;
            while (at.what() == Step.What.GATEWAY) {
                Step.Path path = path(node, version, at);
                if (path == null) return;
                at = version.at(path.to());
            }
            switch (at.what()) {
                case TASK -> {
                    node.put("step", at.id());
                    issue(node, version, at);
                }
                case CALL -> call(node, at);
                case TIMER -> {
                    node.put("step", at.id());
                    if (timed(node, at, node.get("data"))) write(node);
                }
                case END -> {
                    node.put("step", at.id());
                    if (at.error() == null) {
                        node.put("state", "COMPLETE");
                        write(node);
                        ended(node);
                        break;
                    }
                    // An error end event: the instance stands at it, and its error is decided here. The incident
                    // carries the error's code; the detail is what a catch writes.
                    ObjectNode kept = JSON.createObjectNode().put("errorCode", at.error().code());
                    ObjectNode error = kept.deepCopy();
                    if (at.error().detail() != null) error.put("errorDetail", at.error().detail());
                    ObjectNode incident = thrown(node, (ObjectNode) node.get("data"), error, kept, null,
                            "The error end event " + at.id() + " gave an error that no error event catches").incident();
                    if (incident != null) incident(node, incident);
                }
                default -> throw new IllegalStateException("The instance stands at no step it can wait at");
            }
        }

        /**
         * The path the instance takes at {@code gateway}: of the first condition that is true, in the order of the file,
         * or the default when every one is false; a default's own condition is not worked out, and one path out with no
         * condition is taken. Null when the instance is Incident at the gateway: a condition gave no true or false
         * before any was true, or every one is false and there is no default.
         */
        private Step.Path path(ObjectNode node, Version version, Step gateway) {
            JsonNode data = node.get("data");
            Step.Path standard = null;
            for (Step.Path path : gateway.paths()) {
                if (path.id().equals(gateway.defaultPath())) {
                    standard = path;
                    continue;
                }
                if (path.condition() == null) return path;
                Result result = WorkOut.of(version.node(path.condition()), name -> value(data.get(name)));
                if (!(result instanceof Value value) || !value.decides()) {
                    String what = result instanceof NoValue none ? none.what() : "gives " + ((Value) result).words();
                    node.put("step", gateway.id());
                    incident(node, JSON.createObjectNode().put("code", "BUS_CONDITION_NO_VALUE")
                            .put("reason", "The condition of path " + path.id() + " at gateway " + gateway.id()
                                    + " gave no value: it " + what)
                            .put("path", path.id()).put("expression", path.condition()));
                    return null;
                }
                if (value.value().booleanValue()) return path;
            }
            if (standard == null) {
                node.put("step", gateway.id());
                incident(node, "BUS_NO_PATH", "Every condition of gateway " + gateway.id() + " was false, and it has no "
                        + "default path");
            }
            return standard;
        }

        /**
         * The job of the task the instance has reached, its first try, named by the instance and the decision's position,
         * with the instance's data and the task's inputs over it: Waiting; or Incident, and the instance with it, when
         * an input gives no value or takes the data over the instance limit.
         */
        private void issue(ObjectNode node, Version version, Step task) {
            String instance = node.get("id").asText();
            String id = instance + "-" + made.position;
            ObjectNode job = JSON.createObjectNode().put("kind", "job").put("id", id).put("instance", instance)
                    .put("workflow", node.get("workflow").asText()).put("version", version.number).put("step", task.id())
                    .put("type", task.type()).put("try", 1).put("triesLeft", task.tries()).put("state", "WAITING")
                    .put("revision", made.position);
            Worked worked = inputs(version, task, node.get("data"), limits);
            job.set("data", worked.items());
            String subject = "rec." + made.part + ".job." + instance + "." + id + "." + task.type();
            if (worked.incident() != null) {
                Decide.incident(made, subjects.get(instance), node, subject, job, worked.incident());
                return;
            }
            if (!timed(node, task, job.get("data"))) return;
            write(node);
            made.write(subject, bytes(job));
            made.issued(task.type());
        }

        /**
         * The call at {@code step}, where the instance stands: the version its binding gives, the camunda:in copy,
         * and the called instance at its first step; or the call step's incident, naming what to correct.
         */
        void call(ObjectNode node, Step step) {
            String id = node.get("id").asText();
            node.put("step", step.id());
            node.remove("calledInstance");
            if (!call) {
                // A further call of one decision is the go on's.
                write(node);
                made.goOn(id);
                return;
            }
            call = false;
            Version version = called(step);
            if (version == null) {
                incident(node, "VAL_CALLEE_VERSION_ABSENT", "The call " + step.id() + " asks for "
                        + (step.binding() == Step.Binding.LATEST ? "the latest version" : "version " + step.version())
                        + " of workflow " + step.workflow() + ", which is not loaded");
                return;
            }
            ObjectNode data = JSON.createObjectNode();
            copy(step.in(), node.get("data"), data);
            if (over(data, limits.instance())) {
                incident(node, "VAL_VARIABLE_MAP_TOO_LARGE", "The camunda:in copy of call " + step.id() + " would make "
                        + "the called instance over the instance limit of " + limits.instance() + " bytes");
                return;
            }
            // A call made again within its step keeps the time the step started with.
            if (!node.has("time") && !timed(node, step, node.get("data"))) return;
            String calledId = newInstance();
            Step first = version.first();
            ObjectNode called = JSON.createObjectNode().put("kind", "instance").put("id", calledId)
                    .put("workflow", step.workflow()).put("version", version.number).put("step", first.id())
                    .put("state", "ACTIVE").put("revision", made.position);
            called.set("data", data);
            called.put("callingInstance", id);
            node.put("calledInstance", calledId);
            write(node);
            track("rec." + made.part + ".inst." + calledId + "." + step.workflow(), called);
            enter(called, version, first);
        }

        /**
         * The instance moves on to {@code after}, where the path of the event it stands at leads: an error event that
         * caught on its call, or the deadline that ended it. It is this decision's one calling instance moved on.
         */
        void along(ObjectNode node, Version version, Step after) {
            caller = false;
            enter(node, version, after);
        }

        /** The calling instance {@code id} of an error's search: asked for with its version when not held. */
        private ObjectNode above(String id) {
            if (!nodes.containsKey(id) && !found.instances().containsKey(id)) throw new More(Needs.above(id));
            return node(id);
        }

        /**
         * Asks an error of {@code code} at the call steps above {@code lowest}, the instance it arose in, one after
         * another: the call step that called it, then the one that called that instance, and so on, up to the first
         * whose event catches, to a calling instance that is not asked — not Active, not there, no longer at the call, or
         * past the most call steps asked — or to an instance no other called.
         */
        private Asked ask(ObjectNode lowest, String code) {
            List<Above> above = new ArrayList<>();
            ObjectNode below = lowest;
            while (below.has("callingInstance")) {
                String id = below.get("callingInstance").asText();
                if (above.size() == CALLS_ASKED) {
                    return new Asked(above, null, id, PAST_THE_CALLS_ASKED);
                }
                ObjectNode node = above(id);
                if (node == null) return new Asked(above, null, id, "is not there");
                String state = node.get("state").asText();
                if (!state.equals("ACTIVE")) return new Asked(above, null, id, "is " + named(state));
                // A deadline ended that call: the rest of the chain below it is still to end.
                if (!below.get("id").asText().equals(node.path("calledInstance").asText(null))) {
                    return new Asked(above, null, id, "has left the call");
                }
                Version version = version(node.get("workflow").asText(), node.get("version").asLong());
                Step at = version.at(node.get("step").asText());
                if (at == null || at.what() != Step.What.CALL) {
                    throw new IllegalStateException("The calling instance stands at no call");
                }
                above.add(new Above(node, at));
                Step.Catch event = Version.catching(at, code);
                if (event != null) return new Asked(above, event, null, null);
                below = node;
            }
            return new Asked(above, null, null, null);
        }

        /**
         * Decides an error that arose in the instance {@code lowest} and that no event of its own step catches: the
         * search above, what the catch would write into each instance from the lowest up, and the catch when every
         * instance stays within the instance limit. The catch ends {@code lowest}, with {@code data}, and every
         * instance below the catching call step, each with its call's camunda:out copies; it leaves the catching
         * instance Active at the event, with its copies, the code and the detail, its call link removed, and gives
         * the go on that moves it on. A business error's {@code job} is then Error caught.
         *
         * @param data  the data of {@code lowest} as the catch would leave it: with the worker's data for a business
         *              error, measured against the instance limit; its own for an error end event
         * @param error the error as a catch writes it: its code, and its detail when it has one
         * @param kept  what an incident keeps of the error
         * @param job   a business error's job, or null for an error end event
         * @param none  the reason's words when no event catches
         * @return the catch made; a business error's own instance over the instance limit; or the incident of the
         * place the error arose, with nothing written
         */
        Thrown thrown(ObjectNode lowest, ObjectNode data, ObjectNode error, ObjectNode kept, Job job, String none) {
            Asked asked = ask(lowest, error.get("errorCode").asText());
            if (asked.event() == null) {
                ObjectNode incident = JSON.createObjectNode().put("code", "BUS_UNHANDLED_BPMN_ERROR")
                        .put("reason", none + (asked.notAsked() == null ? "" : notAsked(asked.notAsked(), asked.why())));
                incident.setAll(kept);
                if (asked.notAsked() != null) incident.put("notAsked", asked.notAsked());
                return Thrown.incident(incident);
            }
            if (job != null && over(data, limits.instance())) return Thrown.OWN_INSTANCE_OVER_LIMIT;
            // Each instance above as the catch would leave it: its call's copies from the instance below as it would
            // then be, and in the catching one the code and the detail. The same items, never copied.
            List<ObjectNode> written = new ArrayList<>();
            ObjectNode from = data;
            for (Above calling : asked.above()) {
                ObjectNode into = JSON.createObjectNode();
                into.setAll((ObjectNode) calling.node().get("data"));
                copy(calling.call().out(), from, into);
                if (written.size() == asked.above().size() - 1) into.setAll(caught(asked.event(), error));
                if (over(into, limits.instance())) {
                    ObjectNode incident = JSON.createObjectNode().put("code", "VAL_VARIABLE_MAP_TOO_LARGE")
                            .put("reason", "The catch of the error at the error event " + asked.event().event()
                                    + " would take an instance above the one the error arose in over the instance "
                                    + "limit of " + limits.instance() + " bytes");
                    incident.setAll(kept);
                    return Thrown.incident(incident);
                }
                written.add(into);
                from = into;
            }
            // The catch is made: the instances from the lowest up, a business error's job after its instance.
            lowest.set("data", data);
            write(lowest.put("state", "TERMINATED"));
            if (job != null) {
                ObjectNode finished = job.next(made.position).put("state", "ERROR_CAUGHT");
                finished.set("error", error);
                made.write(job.subject, bytes(finished));
            }
            for (int k = 0; k < written.size(); k++) {
                ObjectNode node = asked.above().get(k).node();
                node.set("data", written.get(k));
                if (k < written.size() - 1) {
                    write(node.put("state", "TERMINATED"));
                    continue;
                }
                node.put("step", asked.event().event());
                node.remove("calledInstance");
                node.remove("time");
                write(node);
                made.goOn(node.get("id").asText());
            }
            return Thrown.CAUGHT;
        }

        /**
         * The lift of an instance at a call: a call step in Incident stays so until a retry; a call not yet made
         * is made; a call whose instance has ended moves the instance on with the results the decision that ended that
         * instance gave it then, so a called instance an outside service removed since is as one that has
         * ended.
         */
        void lift(ObjectNode node, Step at) {
            if (node.has("incident")) return;
            String called = node.path("calledInstance").asText(null);
            if (called == null) {
                call(node, at);
                return;
            }
            ObjectNode end = node(called);
            if (end != null && !end.get("state").asText().equals("COMPLETE")) return;
            moveOn(node, version(node.get("workflow").asText(), node.get("version").asLong()), at);
        }

        /**
         * The time the instance carries has come: it leaves its step along the timer event's path, its data as it was;
         * the {@code job} of a task is Cancelled, whatever its state, and the step's incident is gone. At a call the
         * instances below end as a cancel ends them, and the instance stands at the deadline's event until its go on
         * moves it.
         */
        void come(ObjectNode node, Version version, Job job) {
            Step at = version.at(node.get("step").asText());
            String event = node.get("time").get("event").asText();
            node.remove("time");
            node.remove("incident");
            if (at.what() == Step.What.CALL) {
                String called = node.path("calledInstance").asText(null);
                node.remove("calledInstance");
                write(node.put("step", event));
                String id = node.get("id").asText();
                made.goOn(id);
                if (called != null) endBelow(made, id, called, found);
                return;
            }
            if (at.what() == Step.What.TASK) {
                if (job == null) throw new IllegalStateException("The step's time runs and it has no open job");
                // The instance before its job, as it leaves its step; then it stands at the next one.
                write(node);
                made.write(job.subject, bytes(job.cancelled(made.position)));
            }
            enter(node, version, at.what() == Step.What.TIMER ? version.after(at.id()) : version.afterEvent(event));
        }

        /**
         * Starts the times of {@code step}, on {@code data}: the instance carries the one that is due first, or, when
         * one is not usable, is Incident at the step, and this is false.
         */
        private boolean timed(ObjectNode node, Step step, JsonNode data) {
            Times times = times(made, step, data, found);
            if (times.incident() != null) {
                incident(node, times.incident());
                return false;
            }
            if (times.first() != null) node.set("time", times.first());
            return true;
        }

        /** The incident of a call step or a gateway, which has no job: the instance waits at it until a retry. */
        private void incident(ObjectNode node, String code, String reason) {
            incident(node, JSON.createObjectNode().put("code", code).put("reason", reason));
        }

        private void incident(ObjectNode node, ObjectNode incident) {
            node.set("incident", incident);
            made.raise(incident.get("code").asText(), node.get("id").asText(), node.get("workflow").asText(), null);
            write(node);
        }

        /**
         * The items {@code copies} names that {@code from} holds, into {@code to} under their targets: the same items, which
         * no decision changes in place, so that many copies of a large one take no more room than it does.
         */
        private static void copy(List<Step.Copy> copies, JsonNode from, ObjectNode to) {
            for (Step.Copy copy : copies) {
                if (from.has(copy.source())) to.set(copy.target(), from.get(copy.source()));
            }
        }

        /**
         * The instance has reached its end: the instance that called it takes its end now, whatever this decision
         * has done already, so that no later decision needs the instance that ended.
         */
        void ended(ObjectNode node) {
            if (node.has("callingInstance")) takeEnd(node.get("callingInstance").asText(), node);
        }

        /**
         * The calling instance {@code id} takes the end of the instance it called: the camunda:out copy, then it
         * moves on from the call; a Restricted one holds the results and moves on at the lift, and a
         * Faulted one takes nothing. When this decision has moved a calling instance on already, it holds the results
         * at the call, and a go on names it, which has not ended, to move it on.
         */
        private void takeEnd(String id, ObjectNode ended) {
            ObjectNode node = node(id);
            if (node == null) return;
            String state = node.get("state").asText();
            if (!state.equals("ACTIVE") && !state.equals("RESTRICTED")) return;
            // Only the call that runs: its link names the instance that ended, and its step has no incident.
            if (!ended.get("id").asText().equals(node.path("calledInstance").asText(null)) || node.has("incident")) return;
            Version version = version(node.get("workflow").asText(), node.get("version").asLong());
            Step at = version.at(node.get("step").asText());
            if (at == null || at.what() != Step.What.CALL) {
                throw new IllegalStateException("The calling instance stands at no call");
            }
            ObjectNode data = node.get("data").deepCopy();
            copy(at.out(), ended.get("data"), data);
            if (over(data, limits.instance())) {
                incident(node, "VAL_VARIABLE_MAP_TOO_LARGE", "The camunda:out copy of call " + at.id() + " would take "
                        + "the instance over the instance limit of " + limits.instance() + " bytes");
                return;
            }
            node.set("data", data);
            node.remove("time");
            if (state.equals("RESTRICTED")) {
                write(node);
                return;
            }
            if (!caller) {
                // A further calling instance of one decision moves on with the go on.
                write(node);
                made.goOn(id);
                return;
            }
            moveOn(node, version, at);
        }

        /** The instance moves on from the call at {@code at}, whose results it holds: one calling instance a decision. */
        void moveOn(ObjectNode node, Version version, Step at) {
            caller = false;
            node.remove("calledInstance");
            Step after = version.after(at.id());
            if (after == null) throw new IllegalStateException("The call has no step after it");
            enter(node, version, after);
        }
    }

    /** A decision as it is made: the entities it writes, then its outcome and the head. */
    static final class Made {

        final int part;
        final long position;
        final String sender;
        private final Head head;
        private final long largest;
        private final List<Record> entities = new ArrayList<>();
        /** The time each instance the decision took carried when it was read, by the subject of its record. */
        private final Map<String, JsonNode> read = new HashMap<>();
        /** The time records the decision writes, by their subjects, after its entities. */
        private final Map<String, Record> times = new LinkedHashMap<>();
        private final List<Decision.Raised> raised = new ArrayList<>();
        private final List<String> issued = new ArrayList<>();
        private final List<Decision.GoOn> goOns = new ArrayList<>();
        private String code;

        Made(int part, long position, String sender, Head head, Decision.Limits limits) {
            this.part = part;
            this.position = position;
            this.sender = sender;
            this.head = head;
            this.largest = limits.record();
        }

        /** Writes a record; one the decision wrote before under the same subject keeps its place and takes this value. */
        void write(String subject, byte[] record) {
            for (int k = 0; k < entities.size(); k++) {
                if (entities.get(k).subject().equals(subject)) {
                    entities.set(k, new Record(subject, record));
                    return;
                }
            }
            entities.add(new Record(subject, record));
        }

        /** A copy of an instance as it was read, for the decision to change and write. */
        ObjectNode next(Instance instance) {
            if (instance.time() != null) read.put(instance.subject, instance.time());
            return instance.next(position);
        }

        /**
         * Writes an instance, and the time records that follow from it: the start it was read with has ended when the
         * instance no longer carries it, and one it carries that it was not read with runs. An instance that has ended
         * carries no time.
         */
        void instance(String subject, ObjectNode node) {
            String state = node.get("state").asText();
            if (state.equals("COMPLETE") || state.equals("TERMINATED")) node.remove("time");
            write(subject, bytes(node));
            String id = Instance.id(subject);
            JsonNode was = read.get(subject);
            JsonNode is = node.get("time");
            boolean same = was != null && is != null && was.get("start").asLong() == is.get("start").asLong();
            // Written before by this decision, the instance may carry another time now.
            if (was != null) times.remove(TimeRecord.subject(part, id, was.get("start").asLong()));
            times.remove(TimeRecord.subject(part, id, position));
            if (same) return;
            if (was != null) time(TimeRecord.of(part, id, was, false));
            if (is != null) time(TimeRecord.of(part, id, is, true));
        }

        private void time(Record record) {
            times.put(record.subject(), record);
        }

        /** Asks for what the decision does not do, taken up at {@code instance} as this decision leaves it. */
        void goOn(String instance) {
            goOn(instance, null);
        }

        /**
         * Asks for what the decision does not do: at {@code instance} as this decision leaves it, or, for a cancel or a
         * call's deadline, from {@code below}, the first instance it did not end, which {@code instance}, the last it ended, called.
         */
        void goOn(String instance, String below) {
            // One; and a second only for the rest of the chain that the deadline of a call ends.
            if (goOns.size() > 1 || !goOns.isEmpty() && below == null) {
                throw new IllegalStateException("A decision gives one go on, and a second only for the rest of a chain");
            }
            goOns.add(new Decision.GoOn(instance, position, below));
        }

        void clear() {
            entities.clear();
            times.clear();
            raised.clear();
            issued.clear();
            goOns.clear();
        }

        /** A job of {@code type} the decision issues, for the issued counter. */
        void issued(String type) {
            issued.add(type);
        }

        /** An incident the decision raises, or an instance it makes Faulted, for the operator. */
        void raise(String code, String instance, String workflow, String type) {
            raised.add(new Decision.Raised(code, instance, workflow, type));
        }

        /** How many records the decision writes beside its outcome and the head. */
        int count() {
            return entities.size() + times.size();
        }

        /** Refused: the command changes nothing, and only its outcome and the head are written. */
        Decision refused(String code, String reason) {
            clear();
            return refusedWriting(code, reason);
        }

        /**
         * A load refused for its workflows: each one's code and reason, in the order of the load's files; the outcome's
         * own are the first's. A refusal that, naming each, would be over the largest record
         * the broker takes refuses the load for its size and names none, so that the part can write it.
         */
        Decision refused(List<WorkflowReader.Refused> refusals) {
            clear();
            WorkflowReader.Refused first = refusals.get(0);
            code = first.code();
            ObjectNode outcome = outcome("REFUSED").put("code", first.code()).put("reason", first.reason());
            ArrayNode each = outcome.putArray("refusals");
            for (WorkflowReader.Refused refused : refusals) {
                ObjectNode one = each.addObject();
                if (refused.workflow() != null) one.put("workflow", refused.workflow());
                one.put("code", refused.code()).put("reason", refused.reason());
            }
            byte[] written = bytes(outcome);
            if (written.length > largest) {
                return refused(TOO_LARGE, "The load's refusal, naming each workflow it refuses, would be over the largest "
                        + "record the broker takes, " + largest + " bytes; load fewer files at once");
            }
            return decision(written, "refused");
        }

        /** Refused, with what the engine writes of its own beside it: a Faulted instance. */
        Decision refusedWriting(String code, String reason) {
            this.code = code;
            ObjectNode outcome = outcome("REFUSED").put("code", code).put("reason", reason);
            return decision(outcome, "refused");
        }

        /**
         * Carried out, unless a record it writes would be over the largest record the broker takes, which would leave
         * the part unable to write it: then refused, and nothing changes.
         */
        Decision carriedOut(java.util.function.Consumer<ObjectNode> more) {
            for (Record entity : entities) {
                if (entity.data().length > largest) {
                    return refused(TOO_LARGE, "A record the decision writes would be over the largest record the broker "
                            + "takes, " + largest + " bytes");
                }
            }
            ObjectNode outcome = outcome("CARRIED_OUT");
            more.accept(outcome);
            return decision(outcome, "carried out");
        }

        private ObjectNode outcome(String result) {
            return JSON.createObjectNode().put("kind", "outcome").put("command", position).put("result", result);
        }

        private Decision decision(ObjectNode outcome, String result) {
            return decision(bytes(outcome), result);
        }

        private Decision decision(byte[] outcome, String result) {
            Head next = head.decided(position);
            List<Record> records = new ArrayList<>(entities);
            records.addAll(times.values());
            records.add(new Record("rec." + part + ".out." + sender + "." + position, outcome));
            records.add(new Record("rec." + part + ".head", next.json()));
            // Each job the decision makes Waiting goes to its type's channel once the decision is stored.
            List<JobMessage> messages = new ArrayList<>();
            for (Record entity : entities) {
                if (!entity.subject().startsWith("rec." + part + ".job.")) continue;
                Job job = Job.read(entity.subject(), entity.data());
                if (job != null && job.state().equals("WAITING")) messages.add(JobMessage.of(part, job, entity.data()));
            }
            return new Decision(List.copyOf(records), next, result, List.copyOf(messages), List.copyOf(goOns), null, code,
                    List.copyOf(raised), List.copyOf(issued));
        }
    }
}
