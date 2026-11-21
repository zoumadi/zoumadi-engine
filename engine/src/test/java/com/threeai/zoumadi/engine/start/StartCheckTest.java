// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.start;

import com.threeai.zoumadi.engine.part.Decision;
import io.nats.client.api.DiscardPolicy;
import io.nats.client.api.RetentionPolicy;
import io.nats.client.api.StorageType;
import io.nats.client.api.StreamConfiguration;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The start's check of a broker object that exists: each setting the engine relies on refuses the
 * object when it differs, and a refusal names the object and why.
 */
class StartCheckTest {

    private static final Settings SETTINGS = Settings.from(Map.of());
    private static final StreamConfiguration COMMANDS = Start.commandsStream(SETTINGS, 1);
    private static final StreamConfiguration RECORDS = Start.recordsStream(SETTINGS, 1);
    private static final StreamConfiguration JOBS = Start.jobsStream(SETTINGS);
    private static final StreamConfiguration ENGINE = Start.engineStream(SETTINGS);
    private static final List<StreamConfiguration> STREAMS = List.of(COMMANDS, RECORDS, JOBS, ENGINE);
    private static final Settings ROOMS = Settings.from(Map.of(Settings.COMMANDS_ROOM, "1048576",
            Settings.RECORDS_ROOM, "2097152", Settings.JOBS_ROOM, "4194304"));

    @Test
    void limitsWhoseLargestRecordWouldNotFitInTheBrokersLargestMessageStopTheStart() {
        // The largest record: a job in Incident holds the instance's data, a failure text and a business error at once.
        assertDoesNotThrow(() -> Start.checkLimits(Decision.Limits.of(256 * 1024, 512 * 1024, 2 * 1024, 255,
                1024 * 1024)), "the product's defaults fit the broker's default largest message");
        // Each limit fits on its own; the three together do not.
        Start.Refused refused = assertThrows(Start.Refused.class, () -> Start.checkLimits(Decision.Limits.of(
                256 * 1024, 768 * 1024, 2 * 1024, 255, 1024 * 1024)));
        for (String setting : List.of(Settings.COMMAND_LIMIT, Settings.INSTANCE_LIMIT, Settings.FAILURE_TEXT_LIMIT)) {
            assertTrue(refused.getMessage().contains(setting), refused.getMessage());
        }
        // A failure text is counted as the record writes it: each of its bytes may take an escape of six, so 175 KiB,
        // which fits as it is, does not.
        assertThrows(Start.Refused.class, () -> Start.checkLimits(Decision.Limits.of(1024, 1024, 175 * 1024, 255,
                1024 * 1024)));
    }

    @Test
    void theStreamsTheStartMakesPassItsCheck() {
        for (StreamConfiguration stream : STREAMS) assertDoesNotThrow(() -> Start.check(stream, stream));
    }

    @Test
    void otherCopiesAreRefusedWithTheirCode() {
        refused(COMMANDS, StreamConfiguration.builder(COMMANDS).replicas(1).build(), "SYS_REPLICATION_BELOW_MINIMUM");
    }

    @Test
    void aStreamThatRemovesItsOldestWhenFullIsRefused() {
        refused(COMMANDS, StreamConfiguration.builder(COMMANDS).discardPolicy(DiscardPolicy.Old).build(),
                "discard policy");
        refused(RECORDS, StreamConfiguration.builder(RECORDS).discardPolicy(DiscardPolicy.Old).build(),
                "discard policy");
    }

    @Test
    void recordsWithoutAtomicBatchesAreRefused() {
        refused(RECORDS, StreamConfiguration.builder(RECORDS).allowAtomicPublish(false).build(), "atomic batches");
    }

    @Test
    void commandsWithAnotherDuplicateWindowAreRefused() {
        refused(COMMANDS, StreamConfiguration.builder(COMMANDS).duplicateWindow(Duration.ofMinutes(5)).build(),
                "duplicate window");
    }

    @Test
    void aStreamThatMayLoseOrRemoveARecordBeforeAnOutsideServiceIsRefused() {
        for (StreamConfiguration wanted : STREAMS) {
            refused(wanted, StreamConfiguration.builder(wanted).storageType(StorageType.Memory).build(), "memory");
            refused(wanted, StreamConfiguration.builder(wanted).retentionPolicy(RetentionPolicy.Interest).build(),
                    "retention");
            refused(wanted, StreamConfiguration.builder(wanted).retentionPolicy(RetentionPolicy.WorkQueue).build(),
                    "retention");
            refused(wanted, StreamConfiguration.builder(wanted).maxAge(Duration.ofDays(30)).build(), "older than");
            refused(wanted, StreamConfiguration.builder(wanted).maxMessagesPerSubject(1).build(), "per subject");
            refused(wanted, StreamConfiguration.builder(wanted).allowMessageTtl(true).build(), "time to live");
            refused(wanted, StreamConfiguration.builder(wanted).allowRollup(true).build(), "rollup");
        }
    }

    @Test
    void aStreamThatAnswersAReadFromACopyIsRefused() {
        for (StreamConfiguration wanted : STREAMS) {
            refused(wanted, StreamConfiguration.builder(wanted).allowDirect(true).build(), "copy");
        }
    }

    @Test
    void eachStreamHasTheRoomTheDeploymentSetAndAnotherRoomIsRefused() {
        StreamConfiguration commands = Start.commandsStream(ROOMS, 1);
        StreamConfiguration records = Start.recordsStream(ROOMS, 1);
        StreamConfiguration jobs = Start.jobsStream(ROOMS);
        assertEquals(1048576, commands.getMaxBytes());
        assertEquals(2097152, records.getMaxBytes());
        assertEquals(4194304, jobs.getMaxBytes());
        assertEquals(Settings.NO_ROOM, Start.engineStream(ROOMS).getMaxBytes(), "the deployment sets no engine room");
        assertEquals(Settings.NO_ROOM, COMMANDS.getMaxBytes(), "a room the deployment does not set is none");
        for (StreamConfiguration stream : List.of(commands, records, jobs)) {
            assertDoesNotThrow(() -> Start.check(stream, stream));
        }
        refused(commands, StreamConfiguration.builder(commands).maxBytes(Settings.NO_ROOM).build(), "room");
        refused(records, StreamConfiguration.builder(records).maxBytes(1024).build(), "room");
        refused(JOBS, StreamConfiguration.builder(JOBS).maxBytes(4096).build(), "room");
        refused(ENGINE, StreamConfiguration.builder(ENGINE).maxMessages(100).build(), "room");
    }

    @Test
    void theStartWaitsOnlyWhileJetStreamCannotAnswerYet() {
        assertTrue(Start.waits(10008), "JetStream temporarily unavailable, as while a cluster forms");
        assertTrue(Start.waits(-1), "a status the client gives without the broker's code, as for no responders");
        assertFalse(Start.waits(10039), "JetStream not enabled for the account lasts until the deployment acts");
        assertFalse(Start.waits(10023), "insufficient resources lasts until the deployment acts");
        assertFalse(Start.waits(10077), "a store that failed is not waited on at start");
    }

    @Test
    void aStreamTakingOtherChannelsIsRefused() {
        refused(COMMANDS, StreamConfiguration.builder(COMMANDS).subjects("cmd.>").build(), "takes");
    }

    @Test
    void eachPartsCommandsTakeOnlyChannelsThatNameAKindAndASender() {
        // A command's outcome is written under its sender, so every command the part takes names one.
        assertEquals(List.of("cmd.1.*.*", "cmd.1.*.*.>"), COMMANDS.getSubjects());
        assertEquals(List.of("cmd.3.*.*", "cmd.3.*.*.>"), Start.commandsStream(SETTINGS, 3).getSubjects());
        refused(COMMANDS, StreamConfiguration.builder(COMMANDS).subjects("cmd.1.>").build(), "takes");
    }

    private static void refused(StreamConfiguration wanted, StreamConfiguration found, String why) {
        Start.Refused e = assertThrows(Start.Refused.class, () -> Start.check(wanted, found));
        assertTrue(e.getMessage().contains(wanted.getName()) && e.getMessage().contains(why), e.getMessage());
    }
}
