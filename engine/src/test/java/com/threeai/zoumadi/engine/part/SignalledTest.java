// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import java.util.List;
import com.threeai.zoumadi.engine.workflow.Step;
import com.threeai.zoumadi.engine.signals.Signals;
import com.threeai.zoumadi.engine.start.BrokerCodes;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.threeai.zoumadi.engine.part.Faults.refusal;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The counters that a decision stored moves, each by one after its event and with its labels, as the
 * part processor gives them: the command's kind and result, the jobs it issued,
 * what a carried out command did to its job, the incidents and Faulted instances it raised; and a write the broker
 * refused, counted once while it is written again.
 */
class SignalledTest {

    private static final Head HEAD = new Head("n1", 3L, 40);
    private static final long AT = 41;
    private static final Decision.Limits LIMITS = Decision.Limits.of(256 * 1024, 512 * 1024, 10, 255, 1024 * 1024);
    private static final String INSTANCE_SUBJECT = "rec.1.inst.1-7-1.orders";
    private static final String JOB_SUBJECT = "rec.1.job.1-7-1.1-7-1-20.check.credit";
    private static final String REFERENCE = "\"instance\":\"1-7-1\",\"step\":\"Check\",\"job\":\"1-7-1-20\"";
    private static final String TYPE = "check.credit";
    /** Check, then Ship, a service task of type ship, then the end. */
    private static final Version ORDERS = Loaded.version("orders", 2, Step.task("Check", TYPE, 3, Duration.ofSeconds(10)),
            Step.task("Ship", "ship", 2, Duration.ofSeconds(10)), Step.end("End"));
    private static final Steps STEPS = (workflow, version) -> ORDERS;
    private static final Pattern SAMPLE = Pattern.compile("^(\\w+)(?:\\{(.*)})? (\\S+)$");
    private static final Pattern LABEL = Pattern.compile("(\\w+)=\"((?:[^\"\\\\]|\\\\.)*)\"");

    @Test
    void eachCounterADecisionMovesGoesUpByOneWithItsLabels() throws Exception {
        try (Signals signals = new Signals(new PrintStream(OutputStream.nullOutputStream(), true, StandardCharsets.UTF_8))) {
            signals.serve(0);
            Counted counted = new Counted(signals);

            counted.after(worker("take", "{" + REFERENCE + "}", job("WAITING", 1, 3)),
                    decided("take", "carried out"), sample("zoumadi_jobs_taken_total", "job_type", TYPE));
            counted.after(worker("working", "{" + REFERENCE + "}", job("IN_PROCESSING", 1, 3)),
                    decided("working", "carried out"), report("still working"));
            // A done moves the instance to Ship, whose job it issues.
            counted.after(worker("done", report(1, ""), job("IN_PROCESSING", 1, 3)),
                    decided("done", "carried out"), report("done"),
                    sample("zoumadi_jobs_issued_total", "job_type", "ship"));
            counted.after(worker("failure", report(1, ""), job("IN_PROCESSING", 1, 3)),
                    decided("failure", "carried out"), report("failure"));
            // The last try failed: an incident at the job.
            counted.after(worker("failure", report(1, ""), job("IN_PROCESSING", 1, 1)),
                    decided("failure", "carried out"), report("failure"),
                    sample("zoumadi_incidents_total", "code", "BUS_RETRIES_EXHAUSTED"));
            // A business error no step catches: an incident at the job.
            counted.after(worker("error", report(1, ",\"errorCode\":\"LOAN_REFUSED\""), job("IN_PROCESSING", 1, 3)),
                    decided("error", "carried out"), report("business error"),
                    sample("zoumadi_incidents_total", "code", "BUS_UNHANDLED_BPMN_ERROR"));
            // The time keeper's commands name no type: the job's record does.
            counted.after(keeper("wait-passed", job("RETRY_WAITING", 1, 2)),
                    decided("wait-passed", "carried out"),
                    sample("zoumadi_job_bounds_passed_total", "job_type", TYPE, "bound", "wait time"));
            counted.after(keeper("bound-passed", job("IN_PROCESSING", 1, 3)),
                    decided("bound-passed", "carried out"),
                    sample("zoumadi_job_bounds_passed_total", "job_type", TYPE, "bound", "work bound"));
            // A time that comes is counted by its command's kind alone, with the job its path leads to.
            Version pausing = Loaded.version("orders", 2, Step.timer("Check", Loaded.duration("PT1H")),
                    Step.task("Ship", "ship", 2, Duration.ofSeconds(10)), Step.end("End"));
            String waiting = "{\"kind\":\"instance\",\"id\":\"1-7-1\",\"workflow\":\"orders\",\"version\":2,\"step\":\"Check\","
                    + "\"state\":\"ACTIVE\",\"revision\":20,\"data\":{},\"time\":{\"event\":\"Check\","
                    + "\"due\":\"2027-03-01T12:00:00Z\",\"start\":20}}";
            String passed = "cmd.1.time-passed.n2";
            counted.after(new Command(passed, Decide.of(1, AT, passed,
                    "{\"instance\":\"1-7-1\",\"start\":20}".getBytes(StandardCharsets.UTF_8), HEAD, LIMITS,
                    new Found(new Found.Read(INSTANCE_SUBJECT, waiting.getBytes(StandardCharsets.UTF_8)), null),
                    (workflow, version) -> pausing)), decided("time-passed", "carried out"),
                    sample("zoumadi_jobs_issued_total", "job_type", "ship"));
            // A job issued Incident is counted by its code, and as no job issued; a gateway's incident by its code.
            for (String at : new String[] {"Ship", "Gate"}) {
                Version expressions = Loaded.version("orders", 2,
                        Step.task("Check", TYPE, 3, Duration.ofSeconds(10)).to(at),
                        Step.task("Ship", "ship", 2, Duration.ofSeconds(10)).with(List.of(new Step.Parameter("i", "${!x}")),
                                List.of()).to("End"),
                        Step.gateway("Gate", List.of(Walk.path("p", "End", "${x}")), null), Step.end("End"));
                String subject = "cmd.1.done.worker-1." + TYPE;
                counted.after(new Command(subject, Decide.of(1, AT, subject, report(1, "").getBytes(StandardCharsets.UTF_8),
                        HEAD, LIMITS, found(job("IN_PROCESSING", 1, 3)), (workflow, version) -> expressions)),
                        decided("done", "carried out"), report("done"), sample("zoumadi_incidents_total", "code",
                                at.equals("Ship") ? "BUS_PARAMETER_NO_VALUE" : "BUS_CONDITION_NO_VALUE"));
            }
            // A task whose deadline is not usable counts its incident by its code, and no job issued.
            Version timed = Loaded.version("orders", 2, Step.task("Check", TYPE, 3, Duration.ofSeconds(10)).to("Ship"),
                    Step.task("Ship", "ship", 2, Duration.ofSeconds(10))
                            .until(List.of(new Step.Deadline("Late", Loaded.date("${missing}"), "End"))).to("End"),
                    Step.end("End"));
            String reaching = "cmd.1.done.worker-1." + TYPE;
            counted.after(new Command(reaching, Decide.of(1, AT, reaching, report(1, "").getBytes(StandardCharsets.UTF_8),
                    HEAD, LIMITS, found(job("IN_PROCESSING", 1, 3)), (workflow, version) -> timed)),
                    decided("done", "carried out"), report("done"),
                    sample("zoumadi_incidents_total", "code", "BUS_TIMER_NO_VALUE"));
            // A business error an event of its task catches counts as a report, with the job its path leads to; one
            // whose catch would take its instance over the instance limit is refused, and counts nothing of its job.
            Version catching = Loaded.version("orders", 2, Step.task("Check", TYPE, 3, Duration.ofSeconds(10)).to("End")
                    .catching(List.of(new Step.Catch("Refused", null, "Ship", "code", null))),
                    Step.task("Ship", "ship", 2, Duration.ofSeconds(10)).to("End"), Step.end("End"));
            String error = "cmd.1.error.worker-1." + TYPE;
            byte[] erring = report(1, ",\"errorCode\":\"LOAN_REFUSED\"").getBytes(StandardCharsets.UTF_8);
            counted.after(new Command(error, Decide.of(1, AT, error, erring, HEAD, LIMITS, found(job("IN_PROCESSING", 1, 3)),
                    (workflow, version) -> catching)), decided("error", "carried out"), report("business error"),
                    sample("zoumadi_jobs_issued_total", "job_type", "ship"));
            Command overAtTheCatch = new Command(error, Decide.of(1, AT, error, erring, HEAD,
                    Decision.Limits.of(256 * 1024, 10, 10, 255, 1024 * 1024), found(job("IN_PROCESSING", 1, 3)),
                    (workflow, version) -> catching));
            assertEquals("VAL_VARIABLE_MAP_TOO_LARGE", overAtTheCatch.decision().code());
            counted.after(overAtTheCatch, decided("error", "VAL"));
            // A done whose instance reaches an error end event no instance above catches: an incident by its code.
            Version lost = Loaded.version("orders", 2, Step.task("Check", TYPE, 3, Duration.ofSeconds(10)),
                    Step.end("Lost", new Step.EndError("LOST", null)));
            String done = "cmd.1.done.worker-1." + TYPE;
            counted.after(new Command(done, Decide.of(1, AT, done, report(1, "").getBytes(StandardCharsets.UTF_8), HEAD,
                    LIMITS, found(job("IN_PROCESSING", 1, 3)), (workflow, version) -> lost)),
                    decided("done", "carried out"), report("done"),
                    sample("zoumadi_incidents_total", "code", "BUS_UNHANDLED_BPMN_ERROR"));
            // A business error a call step above catches, whose data would take the job's own instance over the
            // instance limit, is refused: nothing its job would have counted.
            Version root = Loaded.version("root", 1, Step.call("Pay", "orders", Step.Binding.LATEST, null)
                    .catching(List.of(new Step.Catch("Any", null, "End", null, null))), Step.end("End"));
            String called = "{\"kind\":\"instance\",\"id\":\"1-7-1\",\"workflow\":\"orders\",\"version\":2,\"step\":\"Check\","
                    + "\"state\":\"ACTIVE\",\"revision\":20,\"data\":{},\"callingInstance\":\"1-6-1\"}";
            String caller = "{\"kind\":\"instance\",\"id\":\"1-6-1\",\"workflow\":\"root\",\"version\":1,\"step\":\"Pay\","
                    + "\"state\":\"ACTIVE\",\"revision\":10,\"data\":{},\"calledInstance\":\"1-7-1\"}";
            Found above = new Found(new Found.Read(INSTANCE_SUBJECT, called.getBytes(StandardCharsets.UTF_8)),
                    new Found.Read(JOB_SUBJECT, job("IN_PROCESSING", 1, 3).getBytes(StandardCharsets.UTF_8)), Map.of(),
                    List.of(), java.util.Set.of(), Map.of("1-6-1", new Found.Read("rec.1.inst.1-6-1.root",
                            caller.getBytes(StandardCharsets.UTF_8))), java.util.Set.of(), null, List.of(), null);
            byte[] large = report(1, ",\"errorCode\":\"E\",\"data\":{\"big\":{\"type\":\"String\",\"value\":\"0123456789\"}}")
                    .getBytes(StandardCharsets.UTF_8);
            Command overAtTheCall = new Command(error, Decide.of(1, AT, error, large, HEAD,
                    Decision.Limits.of(256 * 1024, 10, 10, 255, 1024 * 1024), above,
                    (workflow, version) -> workflow.equals("root") ? root : ORDERS));
            assertEquals("VAL_VARIABLE_MAP_TOO_LARGE", overAtTheCall.decision().code());
            counted.after(overAtTheCall, decided("error", "VAL"));
            // A refused command counts its result's class, and nothing its job would have counted.
            counted.after(worker("take", "{" + REFERENCE + "}", job("DONE", 1, 3)), decided("take", "BUS"));
            // A decision the broker refused for good because of a record: its instance is Faulted.
            counted.after(new Command("cmd.1.done.worker-1." + TYPE, Decide.unwritable(1, AT, "cmd.1.done.worker-1." + TYPE,
                    HEAD, LIMITS, found(job("IN_PROCESSING", 1, 3)))),
                    decided("done", "SYS"), sample("zoumadi_instances_faulted_total"));

            // A write the broker refused is counted once, while it is written again.
            int storage = BrokerCodes.STORAGE_RESOURCES_EXCEEDED;
            Refusals.Refusal full = Refusals.ofWrite(Refusals.Room.RECORDS, storage, "insufficient storage resources");
            Sample refused = sample("zoumadi_broker_write_refusals_total", "code", "SYS_PART_RECORDS_CAPACITY_EXHAUSTED");
            Map<Sample, Double> before = counted.now();
            boolean told = PartProcessor.refusedWrite(signals, 1, full, refusal(storage), false);
            told = PartProcessor.refusedWrite(signals, 1, full, refusal(storage), told);
            Map<Sample, Double> expected = new HashMap<>(before);
            expected.merge(refused, 1.0, Double::sum);
            assertEquals(expected, counted.now(), "counted once, and nothing else");
        }
    }

    // ---- the counters
    // ------------------------------------------------------------------------------------------------

    private record Command(String subject, Decision decision) {
    }

    private record Sample(String name, Map<String, String> labels) {
    }

    private static Sample sample(String name, String... labels) {
        Map<String, String> map = new HashMap<>();
        for (int k = 0; k < labels.length; k += 2) map.put(labels[k], labels[k + 1]);
        return new Sample(name, Map.copyOf(map));
    }

    private static Sample decided(String kind, String result) {
        return sample("zoumadi_commands_decided_total", "part", "1", "kind", kind, "result", result);
    }

    private static Sample report(String report) {
        return sample("zoumadi_job_reports_total", "job_type", TYPE, "report", report);
    }

    /** The metrics endpoint's counters and their values, before and after a decision's signals. */
    private static final class Counted {

        private final Signals signals;

        Counted(Signals signals) {
            this.signals = signals;
        }

        /**
         * Gives the signals of {@code command}'s decision as the part processor does, then checks that each of
         * {@code moved}, and the decision's time by its kind, went up by one, and that no other counter moved.
         */
        void after(Command command, Sample... moved) throws Exception {
            Map<Sample, Double> before = now();
            PartProcessor.signal(signals, 1, command.subject(), command.decision(), System.nanoTime());
            Map<Sample, Double> after = now();
            Map<Sample, Double> expected = new HashMap<>(before);
            for (Sample s : moved) expected.merge(s, 1.0, Double::sum);
            String kind = Channel.of(command.subject()).kind().token;
            expected.merge(sample("zoumadi_command_decision_seconds_count", "kind", kind), 1.0, Double::sum);
            assertEquals(expected, after, command.subject() + " " + command.decision().code());
        }

        /** Every counter's sample of the engine's own metrics, and the decision time's count. */
        Map<Sample, Double> now() throws Exception {
            HttpResponse<String> response = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + signals.port() + "/metrics")).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode());
            Map<Sample, Double> found = new HashMap<>();
            for (String line : response.body().split("\n")) {
                Matcher m = SAMPLE.matcher(line);
                if (!m.matches()) continue;
                String name = m.group(1);
                if (!name.startsWith("zoumadi_") || !(name.endsWith("_total") || name.endsWith("_seconds_count"))) continue;
                Map<String, String> labels = new HashMap<>();
                if (m.group(2) != null) {
                    Matcher l = LABEL.matcher(m.group(2));
                    while (l.find()) labels.put(l.group(1), l.group(2));
                }
                found.put(new Sample(name, Map.copyOf(labels)), Double.parseDouble(m.group(3)));
            }
            return found;
        }
    }

    // ---- the decisions
    // -----------------------------------------------------------------------------------------------

    private static Command worker(String kind, String body, String job) {
        return decide("cmd.1." + kind + ".worker-1." + TYPE, body, job);
    }

    private static Command keeper(String kind, String job) {
        return decide("cmd.1." + kind + ".n2", "{\"job\":\"1-7-1-20\",\"revision\":30}", job);
    }

    private static Command decide(String subject, String body, String job) {
        return new Command(subject, Decide.of(1, AT, subject, body.getBytes(StandardCharsets.UTF_8), HEAD, LIMITS,
                found(job), STEPS));
    }

    private static String report(int tryNumber, String more) {
        return "{" + REFERENCE + ",\"try\":" + tryNumber + more + "}";
    }

    private static Found found(String job) {
        String instance = "{\"kind\":\"instance\",\"id\":\"1-7-1\",\"workflow\":\"orders\",\"version\":2,\"step\":\"Check\","
                + "\"state\":\"ACTIVE\",\"revision\":20,\"data\":{\"amount\":{\"type\":\"Long\",\"value\":42}}}";
        return new Found(new Found.Read(INSTANCE_SUBJECT, instance.getBytes(StandardCharsets.UTF_8)),
                new Found.Read(JOB_SUBJECT, job.getBytes(StandardCharsets.UTF_8)));
    }

    private static String job(String state, int tryNumber, int triesLeft) {
        return "{\"kind\":\"job\",\"id\":\"1-7-1-20\",\"instance\":\"1-7-1\",\"workflow\":\"orders\",\"version\":2,\"step\":\"Check\",\"type\":\"" + TYPE + "\","
                + "\"try\":" + tryNumber + ",\"triesLeft\":" + triesLeft + ",\"state\":\"" + state + "\",\"revision\":30,"
                + "\"data\":{\"amount\":{\"type\":\"Long\",\"value\":42}}"
                + (state.equals("RETRY_WAITING") ? ",\"wait\":\"PT10S\"" : "") + "}";
    }
}
