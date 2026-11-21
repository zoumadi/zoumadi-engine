// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine;

import org.junit.jupiter.api.Test;

import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The program's start, run in a JVM of its own, since it ends with an exit code: a start it cannot make is refused with
 * one line naming the setting, and exit 2.
 */
class MainTest {

    @Test
    void aMetricsPortAlreadyTakenRefusesTheStartNamingTheSetting() throws Exception {
        try (ServerSocket taken = new ServerSocket(0)) {
            ProcessBuilder program = new ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp", System.getProperty("java.class.path"), Main.class.getName());
            // Every other setting takes its default.
            program.environment().clear();
            program.environment().put("ZOUMADI_METRICS_PORT", Integer.toString(taken.getLocalPort()));
            program.redirectError(ProcessBuilder.Redirect.DISCARD);
            Process started = program.start();
            if (!started.waitFor(60, TimeUnit.SECONDS)) {
                started.destroyForcibly();
                throw new AssertionError("the program did not end");
            }
            List<String> lines = new String(started.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                    .lines().toList();
            assertEquals(2, started.exitValue(), String.join("\n", lines));
            assertEquals(1, lines.size(), String.join("\n", lines));
            assertTrue(lines.get(0).contains("Start refused") && lines.get(0).contains("ZOUMADI_METRICS_PORT"),
                    lines.get(0));
        }
    }
}
