// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine;

import com.threeai.zoumadi.engine.start.Settings;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SettingsTest {

    @Test
    void aSettingTheDeploymentDoesNotGiveHasTheProductDefault() {
        Settings settings = Settings.from(Map.of());
        assertEquals(3, settings.replicas());
        assertEquals(1, settings.parts());
        assertEquals("nats://127.0.0.1:4222", settings.server());
        assertEquals(Duration.ofMinutes(2), settings.repeatWindow());
        assertEquals(9464, settings.metricsPort());
        assertEquals(256 * 1024, settings.commandLimit());
        assertNull(settings.credentials());
        assertNull(settings.tlsCa());
        assertNull(settings.spansAddress(), "no spans unless the deployment gives an address");
        assertEquals(Settings.NO_ROOM, settings.commandsRoom());
        assertEquals(Settings.NO_ROOM, settings.recordsRoom());
        assertEquals(Settings.NO_ROOM, settings.jobsRoom());
    }

    @Test
    void theDeploymentsValuesAreTaken() {
        Settings settings = Settings.from(Map.of("ZOUMADI_REPLICAS", "1", "ZOUMADI_PARTS", "12",
                "ZOUMADI_REPEAT_WINDOW", "PT10M", "ZOUMADI_SERVER", "tls://127.0.0.1:4222",
                "ZOUMADI_CREDENTIALS", "/run/secrets/engine.creds", "ZOUMADI_COMMANDS_ROOM", "1073741824",
                "ZOUMADI_RECORDS_ROOM", "8589934592", "ZOUMADI_JOBS_ROOM", "1048576",
                "ZOUMADI_METRICS_PORT", "65535", "ZOUMADI_SPANS_ADDRESS", "http://collector:4318"));
        assertEquals(1, settings.replicas());
        assertEquals(12, settings.parts());
        assertEquals(Duration.ofMinutes(10), settings.repeatWindow());
        assertEquals("tls://127.0.0.1:4222", settings.server());
        assertEquals("/run/secrets/engine.creds", settings.credentials());
        assertEquals(1073741824L, settings.commandsRoom());
        assertEquals(8589934592L, settings.recordsRoom());
        assertEquals(1048576L, settings.jobsRoom());
        assertEquals(65535, settings.metricsPort());
        assertEquals("http://collector:4318", settings.spansAddress());
    }

    @Test
    void aValueOutsideItsFormStopsTheStartAndNamesTheSetting() {
        for (Map<String, String> wrong : new Map[] {Map.of("ZOUMADI_PARTS", "0"), Map.of("ZOUMADI_PARTS", "many"),
                Map.of("ZOUMADI_REPLICAS", "-1"), Map.of("ZOUMADI_REPEAT_WINDOW", "PT0S"),
                Map.of("ZOUMADI_REPEAT_WINDOW", "two minutes"), Map.of("ZOUMADI_COMMANDS_ROOM", "0"),
                Map.of("ZOUMADI_RECORDS_ROOM", "-5"), Map.of("ZOUMADI_JOBS_ROOM", "a lot"),
                Map.of("ZOUMADI_INSTANCE_LIMIT", "0"), Map.of("ZOUMADI_FAILURE_TEXT_LIMIT", "0"),
                Map.of("ZOUMADI_CORRELATION_KEY_LIMIT", "none"), Map.of("ZOUMADI_METRICS_PORT", "0"),
                Map.of("ZOUMADI_METRICS_PORT", "65536"), Map.of("ZOUMADI_SPANS_ADDRESS", "collector:4318"),
                Map.of("ZOUMADI_SPANS_ADDRESS", "ftp://collector:4318"), Map.of("ZOUMADI_SPANS_ADDRESS", "http://"),
                Map.of("ZOUMADI_SPANS_ADDRESS", "http://collector:4318/a b")}) {
            Settings.Refused refused = assertThrows(Settings.Refused.class, () -> Settings.from(wrong));
            assertTrue(refused.getMessage().startsWith(wrong.keySet().iterator().next()), refused.getMessage());
        }
    }

    @Test
    void eachJobTypesWorkBoundIsTheDeploymentsAndFiveMinutesForATypeItDoesNotName() {
        assertEquals(Duration.ofMinutes(5), Settings.from(Map.of()).workBound("check.credit"));
        Settings set = Settings.from(Map.of("ZOUMADI_WORK_BOUNDS", " check.credit=PT10M\n ship=PT30S  a=b=PT1M "));
        assertEquals(Duration.ofMinutes(10), set.workBound("check.credit"));
        assertEquals(Duration.ofSeconds(30), set.workBound("ship"));
        assertEquals(Duration.ofMinutes(1), set.workBound("a=b"), "a type may hold '=': the duration follows the last");
        assertEquals(Duration.ofMinutes(5), set.workBound("check"), "a type the deployment does not name");
        assertEquals(Duration.ofMinutes(5), Settings.from(Map.of("ZOUMADI_WORK_BOUNDS", " ")).workBound("ship"));
    }

    @Test
    void aWorkBoundOutsideItsFormStopsTheStartAndNamesTheSetting() {
        String control = "a" + (char) 1 + "b=PT1M";
        String outsideTheBmp = "a" + new String(Character.toChars(0x1F600)) + "=PT1M";
        for (String wrong : List.of("check.credit", "check.credit=", "=PT1M", "check.credit=PT0S", "check.credit=-PT1M",
                "check.credit=10s", "check..credit=PT1M", ".check=PT1M", "check.=PT1M", "_check=PT1M", "check*=PT1M",
                "check>=PT1M", control, outsideTheBmp, "a\u00a0b=PT1M", "x".repeat(257) + "=PT1M",
                "ship=PT1M ship=PT2M")) {
            Settings.Refused refused = assertThrows(Settings.Refused.class,
                    () -> Settings.from(Map.of("ZOUMADI_WORK_BOUNDS", wrong)), wrong);
            assertTrue(refused.getMessage().startsWith("ZOUMADI_WORK_BOUNDS"), refused.getMessage());
        }
        assertEquals(Duration.ofSeconds(1), Settings.from(Map.of("ZOUMADI_WORK_BOUNDS", "x".repeat(256) + "=PT1S"))
                .workBound("x".repeat(256)), "a type of 256 characters");
    }

    @Test
    void theDataLimitsOfAnInstanceAFailureTextAndACorrelationKeyAreTheDeploymentsWithTheProductsDefaults() {
        Settings defaults = Settings.from(Map.of());
        assertEquals(512 * 1024, defaults.instanceLimit());
        assertEquals(2 * 1024, defaults.failureTextLimit());
        assertEquals(255, defaults.correlationKeyLimit());
        Settings set = Settings.from(Map.of("ZOUMADI_COMMAND_LIMIT", "1000", "ZOUMADI_INSTANCE_LIMIT", "1000",
                "ZOUMADI_FAILURE_TEXT_LIMIT", "10", "ZOUMADI_CORRELATION_KEY_LIMIT", "1000"));
        assertEquals(1000, set.instanceLimit(), "an instance limit may equal the command limit");
        assertEquals(10, set.failureTextLimit());
        assertEquals(1000, set.correlationKeyLimit());
        // The instance limit is at least the command limit.
        Settings.Refused below = assertThrows(Settings.Refused.class, () -> Settings.from(
                Map.of("ZOUMADI_COMMAND_LIMIT", "1001", "ZOUMADI_INSTANCE_LIMIT", "1000")));
        assertTrue(below.getMessage().startsWith("ZOUMADI_INSTANCE_LIMIT"), below.getMessage());
        assertTrue(below.getMessage().contains("command limit"), below.getMessage());
    }
}
