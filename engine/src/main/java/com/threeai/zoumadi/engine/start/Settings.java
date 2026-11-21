// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.start;

import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The deployment's settings, read once when the program starts. Each one the deployment does not
 * give has the product's default; a value outside its form stops the start, and the refusal names the setting.
 *
 * <p>The names are the engine's environment variables.
 *
 * @param server       the broker server beside the engine
 * @param credentials  the file of the engine's credential, as the deployment's identity service gives it; none when the
 *                     server asks for none
 * @param tlsCa        the file of the authorities whose certificates the engine trusts on its TLS connection; none for
 *                     the system's own
 * @param replicas     the copies {@code R} of every broker object
 * @param parts        the number of parts
 * @param repeatWindow the commands' duplicate window
 * @param metricsPort  the port of the metrics endpoint
 * @param spansAddress the address of the OpenTelemetry collector the engine sends its spans to; none when it gives none
 * @param commandLimit the data limit of one command, in bytes
 * @param instanceLimit the data limit of one instance, in bytes, at least the command limit
 * @param failureTextLimit the most of a failure text that is kept, in UTF-8 bytes
 * @param correlationKeyLimit the most characters (code points) of a correlation key
 * @param commandsRoom the room of each part's commands, in bytes, or {@link #NO_ROOM}
 * @param recordsRoom  the room of each part's records, in bytes, or {@link #NO_ROOM}
 * @param jobsRoom     the room of the job channels, in bytes, or {@link #NO_ROOM}
 * @param workBounds   the work bound of each job type the deployment names; every other type has {@link #WORK_BOUND}
 */
public record Settings(String server, String credentials, String tlsCa, int replicas, int parts, Duration repeatWindow,
                       int metricsPort, String spansAddress, int commandLimit, int instanceLimit, int failureTextLimit,
                       int correlationKeyLimit, long commandsRoom, long recordsRoom, long jobsRoom,
                       Map<String, Duration> workBounds) {

    public static final String SERVER = "ZOUMADI_SERVER";
    public static final String CREDENTIALS = "ZOUMADI_CREDENTIALS";
    public static final String TLS_CA = "ZOUMADI_TLS_CA";
    public static final String REPLICAS = "ZOUMADI_REPLICAS";
    public static final String PARTS = "ZOUMADI_PARTS";
    public static final String REPEAT_WINDOW = "ZOUMADI_REPEAT_WINDOW";
    public static final String METRICS_PORT = "ZOUMADI_METRICS_PORT";
    public static final String SPANS_ADDRESS = "ZOUMADI_SPANS_ADDRESS";
    public static final String COMMAND_LIMIT = "ZOUMADI_COMMAND_LIMIT";
    public static final String INSTANCE_LIMIT = "ZOUMADI_INSTANCE_LIMIT";
    public static final String FAILURE_TEXT_LIMIT = "ZOUMADI_FAILURE_TEXT_LIMIT";
    public static final String CORRELATION_KEY_LIMIT = "ZOUMADI_CORRELATION_KEY_LIMIT";
    public static final String COMMANDS_ROOM = "ZOUMADI_COMMANDS_ROOM";
    public static final String RECORDS_ROOM = "ZOUMADI_RECORDS_ROOM";
    public static final String JOBS_ROOM = "ZOUMADI_JOBS_ROOM";
    public static final String WORK_BOUNDS = "ZOUMADI_WORK_BOUNDS";

    /** The work bound of a job type the deployment names none for. */
    public static final Duration WORK_BOUND = Duration.ofMinutes(5);
    /** A character of a job type's segment, as {@code api/asyncapi.yaml} gives it. */
    private static final String TYPE_CHARACTER = "[\\x{21}-\\x{29}\\x{2B}-\\x{2D}\\x{2F}-\\x{3D}\\x{3F}-\\x{7E}"
            + "\\x{A1}-\\x{167F}\\x{1681}-\\x{1FFF}\\x{200B}-\\x{2027}\\x{202A}-\\x{202E}\\x{2030}-\\x{205E}"
            + "\\x{2060}-\\x{2FFF}\\x{3001}-\\x{D7FF}\\x{E000}-\\x{FFFF}]";
    /** A job type: segments joined by single dots, not beginning with {@code _}, at most 256 characters. */
    private static final Pattern TYPE = Pattern.compile("(?!_)" + TYPE_CHARACTER + "+(\\." + TYPE_CHARACTER + "+)*");

    /** A room the deployment does not set: the broker account's storage, shared with every other such room. */
    public static final long NO_ROOM = -1;

    /** A setting the engine cannot run with; its message begins with the setting's name. */
    public static final class Refused extends RuntimeException {
        Refused(String setting, String why) {
            super(setting + ": " + why);
        }
    }

    public static Settings from(Map<String, String> environment) {
        int commandLimit = whole(environment, COMMAND_LIMIT, 256 * 1024, 1);
        int instanceLimit = whole(environment, INSTANCE_LIMIT, 512 * 1024, 1);
        // An instance holds at least what one command may carry into it.
        if (instanceLimit < commandLimit) {
            throw new Refused(INSTANCE_LIMIT, "must be at least the command limit, " + commandLimit + " bytes");
        }
        return new Settings(
                environment.getOrDefault(SERVER, "nats://127.0.0.1:4222"),
                environment.get(CREDENTIALS),
                environment.get(TLS_CA),
                whole(environment, REPLICAS, 3, 1),
                whole(environment, PARTS, 1, 1),
                duration(environment, REPEAT_WINDOW, Duration.ofMinutes(2)),
                port(environment, METRICS_PORT, 9464),
                address(environment, SPANS_ADDRESS),
                commandLimit,
                instanceLimit,
                whole(environment, FAILURE_TEXT_LIMIT, 2 * 1024, 1),
                whole(environment, CORRELATION_KEY_LIMIT, 255, 1),
                room(environment, COMMANDS_ROOM),
                room(environment, RECORDS_ROOM),
                room(environment, JOBS_ROOM),
                workBounds(environment));
    }

    /** The work bound of {@code type}: the deployment's, or {@link #WORK_BOUND}. */
    public Duration workBound(String type) {
        return workBounds.getOrDefault(type, WORK_BOUND);
    }

    /**
     * The work bounds the deployment names: entries apart by whitespace, which no job type holds, each a type, {@code
     * =}
     * and a duration above zero in ISO 8601; a type may hold {@code =}, so the duration follows the last one.
     */
    private static Map<String, Duration> workBounds(Map<String, String> environment) {
        String value = environment.get(WORK_BOUNDS);
        if (value == null || value.isBlank()) return Map.of();
        Map<String, Duration> bounds = new HashMap<>();
        for (String entry : value.trim().split("\\s+")) {
            int at = entry.lastIndexOf('=');
            String type = at < 0 ? "" : entry.substring(0, at);
            if (type.length() > 256 || !TYPE.matcher(type).matches()) {
                throw new Refused(WORK_BOUNDS, "each entry must be a job type, '=' and a duration; a type is 1 to 256 "
                        + "characters in segments joined by single dots, with no whitespace, control character, '*', '>' "
                        + "or character outside the Basic Multilingual Plane, not beginning with '_'");
            }
            Duration bound;
            try {
                bound = Duration.parse(entry.substring(at + 1));
            } catch (DateTimeParseException e) {
                throw new Refused(WORK_BOUNDS, "each entry's duration must be in ISO-8601, such as PT5M");
            }
            if (bound.isNegative() || bound.isZero()) throw new Refused(WORK_BOUNDS, "each duration must be above zero");
            if (bounds.put(type, bound) != null) throw new Refused(WORK_BOUNDS, "names a job type twice");
        }
        return Map.copyOf(bounds);
    }

    /** A port number, from 1 to 65535. */
    private static int port(Map<String, String> environment, String name, int fallback) {
        int port = whole(environment, name, fallback, 1);
        if (port > 65535) throw new Refused(name, "must be a port number from 1 to 65535");
        return port;
    }

    /** An http or https address with its host, or none when the deployment gives none. */
    private static String address(Map<String, String> environment, String name) {
        String value = environment.get(name);
        if (value == null) return null;
        try {
            URI uri = new URI(value.trim());
            if (("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) && uri.getHost() != null) {
                return uri.toString();
            }
        } catch (URISyntaxException e) {
            // Refused below, as any other value outside the form.
        }
        throw new Refused(name, "must be an http or https address with its host, such as http://collector:4318");
    }

    private static long room(Map<String, String> environment, String name) {
        String value = environment.get(name);
        if (value == null) return NO_ROOM;
        try {
            long bytes = Long.parseLong(value.trim());
            if (bytes < 1) throw new Refused(name, "must be a whole number of bytes above zero");
            return bytes;
        } catch (NumberFormatException e) {
            throw new Refused(name, "must be a whole number of bytes above zero");
        }
    }

    private static int whole(Map<String, String> environment, String name, int fallback, int least) {
        String value = environment.get(name);
        if (value == null) return fallback;
        try {
            int number = Integer.parseInt(value.trim());
            if (number < least) throw new Refused(name, "must be a whole number of at least " + least);
            return number;
        } catch (NumberFormatException e) {
            throw new Refused(name, "must be a whole number of at least " + least);
        }
    }

    private static Duration duration(Map<String, String> environment, String name, Duration fallback) {
        String value = environment.get(name);
        if (value == null) return fallback;
        try {
            Duration d = Duration.parse(value.trim());
            if (d.isNegative() || d.isZero()) throw new Refused(name, "must be a duration above zero");
            return d;
        } catch (DateTimeParseException e) {
            throw new Refused(name, "must be an ISO-8601 duration, such as PT2M");
        }
    }
}
