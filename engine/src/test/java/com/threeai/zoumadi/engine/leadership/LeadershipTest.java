// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.leadership;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.threeai.zoumadi.engine.signals.Signals;
import io.nats.client.JetStreamApiException;
import io.nats.client.api.ApiResponse;
import io.nats.client.support.JsonParser;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Leadership learns which parts its server leads from the streams' state alone: a part's leader notice and its give-up
 * read that part's state, the start
 * and the client's dropped messages every part's; a state that shows no leader changes nothing; a read not answered is
 * made again, and a refused one is logged once while it is.
 */
class LeadershipTest {

    private static final String NOTICE = "$JS.EVENT.ADVISORY.STREAM.LEADER_ELECTED.";

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final Signals signals = new Signals(new PrintStream(out, true, StandardCharsets.UTF_8));
    private final FakeState state = new FakeState();
    private final FakeProcessors processors = new FakeProcessors();
    private final List<Integer> followed = new ArrayList<>();
    private final List<Integer> forgotten = new ArrayList<>();
    private final Leadership leadership = new Leadership("s1", 3, state, processors, signals, followed::add,
            forgotten::add);

    @AfterEach
    void close() {
        signals.close();
    }

    @Test
    void aPartsNoticeReadsThatPartsStateOnly() {
        leadership.notice(NOTICE + "PART_2");
        leadership.readPending();
        assertEquals(List.of(2), state.reads);
    }

    @Test
    void aNoticeOfAnotherStreamReadsNothing() {
        for (String stream : List.of("COMMANDS_2", "JOBS", "ENGINE", "PART_4", "PART_0", "PART_x", "PARTS_1")) {
            leadership.notice(NOTICE + stream);
        }
        leadership.readPending();
        assertEquals(List.of(), state.reads);
    }

    @Test
    void theStartAndDroppedMessagesReadEveryPartsState() {
        leadership.readAll();
        leadership.readPending();
        assertEquals(List.of(1, 2, 3), state.reads);

        leadership.dropped();
        leadership.readPending();
        assertEquals(List.of(1, 2, 3, 1, 2, 3), state.reads);
        JsonNode line = lines("The client dropped messages").getFirst();
        assertEquals("WARN", line.path("level").asText());
        assertFalse(line.has("code"));
    }

    @Test
    void aPartItsServerLeadsGetsAProcessorAndOneAnotherServerLeadsLosesIt() {
        state.leaders.putAll(Map.of(1, "s1", 2, "s2", 3, "s1"));
        leadership.readAll();
        leadership.readPending();
        assertEquals(List.of(1, 3), processors.started());
        assertEquals(List.of(1, 3), followed);

        state.leaders.put(1, "s2");
        leadership.notice(NOTICE + "PART_1");
        leadership.readPending();
        assertTrue(processors.made.getFirst().stopped);
        assertEquals(List.of(1), forgotten);
        JsonNode given = lines("Part given up").getFirst();
        assertEquals(1, given.path("context").path("part").asInt());
        assertEquals("s2", given.path("context").path("leader").asText());

        // A notice for a part whose processor runs and whose server still leads changes nothing.
        leadership.notice(NOTICE + "PART_3");
        leadership.readPending();
        assertEquals(List.of(1, 3), processors.started());
    }

    @Test
    void aStateThatShowsNoLeaderChangesNothing() {
        state.leaders.put(1, "s1");
        leadership.readAll();
        leadership.readPending();
        assertEquals(List.of(1), processors.started());

        state.leaders.put(1, null);
        state.leaders.put(2, null);
        leadership.readAll();
        assertEquals(Set.of(), leadership.readPending());
        assertFalse(processors.made.getFirst().stopped);
        assertEquals(List.of(1), processors.started());
        assertEquals(List.of(), forgotten);
    }

    @Test
    void aGiveUpReadsThatPartAndStartsAProcessorOnlyWhenItsServerStillLeads() {
        state.leaders.put(2, "s1");
        leadership.notice(NOTICE + "PART_2");
        leadership.readPending();
        state.reads.clear();

        processors.made.getFirst().gaveUp.run();
        assertEquals(List.of(2), forgotten);
        leadership.readPending();
        assertEquals(List.of(2), state.reads);
        assertEquals(List.of(2, 2), processors.started());

        state.leaders.put(2, "s3");
        processors.made.getLast().gaveUp.run();
        leadership.readPending();
        assertEquals(List.of(2, 2), processors.started());
        assertEquals(List.of(2, 2), forgotten);

        // A give-up of a processor leadership has already replaced changes nothing of the one that replaced it.
        state.leaders.put(2, "s1");
        leadership.notice(NOTICE + "PART_2");
        leadership.readPending();
        processors.made.getFirst().gaveUp.run();
        assertEquals(List.of(2, 2), forgotten);
    }

    @Test
    void aReadNotAnsweredIsMadeAgainAndARefusedOneIsLoggedOnceWhileItIs() {
        state.leaders.put(2, "s1");
        state.failures.put(2, refusal(10039));
        state.failures.put(3, new IOException("timed out"));
        leadership.readAll();
        assertEquals(Set.of(2, 3), leadership.readPending());
        assertEquals(List.of(), processors.started());

        leadership.readAgain(Set.of(2, 3));
        assertEquals(Set.of(2, 3), leadership.readPending());
        List<JsonNode> refused = lines("A read the broker refused");
        assertEquals(1, refused.size());
        assertEquals("ERROR", refused.getFirst().path("level").asText());
        assertEquals("SYS_BROKER_READ_REFUSAL_10039", refused.getFirst().path("code").asText());
        assertEquals(2, refused.getFirst().path("context").path("part").asInt());

        state.failures.remove(2);
        leadership.readAgain(Set.of(2));
        assertEquals(Set.of(), leadership.readPending());
        assertEquals(List.of(2), processors.started());

        // Answered once, a later refusal is logged again; JetStream that cannot answer yet is waited for, not logged.
        state.failures.put(2, refusal(10039));
        state.failures.put(1, refusal(10008));
        state.failures.put(3, refusal(-1));
        leadership.readAll();
        assertEquals(Set.of(1, 2, 3), leadership.readPending());
        assertEquals(2, lines("A read the broker refused").size());
    }

    private List<JsonNode> lines(String message) {
        ObjectMapper json = new ObjectMapper();
        List<JsonNode> found = new ArrayList<>();
        for (String line : out.toString(StandardCharsets.UTF_8).split("\n")) {
            if (line.isBlank()) continue;
            try {
                JsonNode node = json.readTree(line);
                if (message.equals(node.path("message").asText())) found.add(node);
            } catch (IOException e) {
                throw new AssertionError(line, e);
            }
        }
        return found;
    }

    private static JetStreamApiException refusal(int code) {
        String error = "{\"error\":{\"code\":503,\"err_code\":" + code + ",\"description\":\"refused\"}}";
        return new JetStreamApiException(new ApiResponse<Void>(JsonParser.parseUnchecked(error)) {
        });
    }

    private static final class FakeState implements Leadership.State {
        final Map<Integer, String> leaders = new HashMap<>();
        final Map<Integer, Exception> failures = new HashMap<>();
        final List<Integer> reads = new ArrayList<>();

        @Override
        public String leader(int part) throws IOException, JetStreamApiException {
            reads.add(part);
            Exception failure = failures.get(part);
            if (failure instanceof IOException e) throw e;
            if (failure instanceof JetStreamApiException e) throw e;
            return leaders.get(part);
        }
    }

    private static final class FakeProcessor implements Leadership.Processor {
        final int part;
        final Runnable gaveUp;
        boolean started;
        boolean stopped;

        FakeProcessor(int part, Runnable gaveUp) {
            this.part = part;
            this.gaveUp = gaveUp;
        }

        @Override
        public void start() {
            started = true;
        }

        @Override
        public void stop() {
            stopped = true;
        }
    }

    private static final class FakeProcessors implements Leadership.Processors {
        final List<FakeProcessor> made = new ArrayList<>();

        @Override
        public Leadership.Processor make(int part, Runnable gaveUp) {
            FakeProcessor processor = new FakeProcessor(part, gaveUp);
            made.add(processor);
            return processor;
        }

        List<Integer> started() {
            return made.stream().filter(p -> p.started).map(p -> p.part).toList();
        }
    }
}
