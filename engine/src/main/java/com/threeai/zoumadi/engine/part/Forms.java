// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.part;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.threeai.zoumadi.engine.expression.Value;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** The forms of {@code api/asyncapi.yaml} that the decisions check, and the JSON the engine reads and writes. */
final class Forms {

    /** Reads and writes JSON keeping every number exactly as written: the engine carries a value without reading it. */
    static final ObjectMapper JSON = JsonMapper.builder().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES).build();

    /** An instance's identity: {@code <part>-<position>-<k>}. */
    static final Pattern INSTANCE = Pattern.compile("[1-9][0-9]*-[1-9][0-9]*-[1-9][0-9]*");
    /** A job's identity: {@code <instance>-<position>}. */
    static final Pattern JOB = Pattern.compile("[1-9][0-9]*-[1-9][0-9]*-[1-9][0-9]*-[1-9][0-9]*");
    /** A wait: an ISO 8601 duration of days, hours, minutes and seconds, as the spec gives it. */
    static final Pattern DURATION = Pattern.compile(
            "P(?!$)([0-9]+D)?(T(?=[0-9])([0-9]+H)?([0-9]+M)?([0-9]+(\\.[0-9]+)?S)?)?");
    /** A moment in UTC, as the engine writes it. */
    private static final Pattern MOMENT = Pattern.compile(
            "(-[0-9]{4,10}|[0-9]{4})-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?Z");

    /** Whether {@code text} is a moment in the spec's form and names one there is. */
    static boolean moment(String text) {
        if (!MOMENT.matcher(text).matches()) return false;
        try {
            Instant.parse(text);
            return true;
        } catch (DateTimeException e) {
            return false;
        }
    }

    /**
     * Whether {@code text} is a wait in the spec's form a duration holds: at most nine digits after the seconds' point
     * and under 2⁶³ seconds in all.
     */
    static boolean duration(String text) {
        if (!DURATION.matcher(text).matches()) return false;
        try {
            Duration.parse(text);
            return true;
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    /** A request identity: 1 to 256 letters, digits and {@code / _ = . -}. */
    static final Pattern REQUEST = Pattern.compile("[A-Za-z0-9/_=.-]{1,256}");
    /** A workflow's name: segments of letters, digits and {@code - _ / =} joined by single dots, at most {@link #NAME} characters. */
    static final Pattern WORKFLOW = Pattern.compile("[A-Za-z0-9_/=-]+(\\.[A-Za-z0-9_/=-]+)*");
    static final int NAME = 256;
    /** A data name: at least one character, none a control character or outside the Basic Multilingual Plane. */
    static final Pattern ITEM = Pattern.compile("[\\x{20}-\\x{7E}\\x{A0}-\\x{D7FF}\\x{E000}-\\x{FFFF}]+");
    /** The types of value the product carries. */
    static final Set<String> TYPES = Set.of("String", "Long", "Double", "Boolean", "Date", "Json", "Bytes",
            "Null");
    /** What a Camunda 7 value of a type the product does not carry is sent as instead. */
    static final Map<String, String> INSTEAD = Map.of("Integer", "Long", "Short", "Long", "Xml", "String",
            "Object", "Json", "File", "Bytes");

    private static final Pattern DATE = Pattern.compile(
            "[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3}[+-][0-9]{4}");

    private Forms() {
    }

    /**
     * What a value of {@code type}, one of {@link #TYPES}, must be when {@code value} is not in its form; null when it
     * is. Every type may be null.
     */
    static String unlike(String type, JsonNode value) {
        if (value.isNull()) return null;
        return switch (type) {
            case "String" -> value.isTextual() ? null : "a text";
            case "Long" -> value.isIntegralNumber() && value.canConvertToLong() ? null : "a whole number within 64 bits";
            case "Double" -> value.isNumber() ? null : "a number";
            case "Boolean" -> value.isBoolean() ? null : "true or false";
            case "Date" -> value.isTextual() && date(value.textValue()) ? null
                    : "a date written as yyyy-MM-dd'T'HH:mm:ss.SSSZ";
            case "Bytes" -> value.isTextual() && base64(value.textValue()) ? null : "bytes in base64";
            case "Json" -> null;
            default -> "null";
        };
    }

    private static boolean date(String text) {
        if (!DATE.matcher(text).matches()) return false;
        try {
            Value.date(text);
            return true;
        } catch (DateTimeException e) {
            return false;
        }
    }

    /** Whether the text is base64 with its padding: read by hand, for a value as large as a command holds. */
    private static boolean base64(String text) {
        if (text.length() % 4 != 0) return false;
        int end = text.length() - (text.endsWith("==") ? 2 : text.endsWith("=") ? 1 : 0);
        for (int k = 0; k < end; k++) {
            char c = text.charAt(k);
            if (!(c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '+' || c == '/')) return false;
        }
        return true;
    }

    /** The body as JSON, or null when it is not JSON. */
    static JsonNode read(byte[] body) {
        try {
            return JSON.readTree(body);
        } catch (IOException e) {
            return null;
        }
    }

    static byte[] bytes(JsonNode node) {
        try {
            return JSON.writeValueAsBytes(node);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A field, or null when the command does not carry it: a field whose value is null is taken as not carried. */
    static JsonNode field(JsonNode command, String name) {
        JsonNode value = command.get(name);
        return value == null || value.isNull() ? null : value;
    }

    /** Whether an identity of an instance or a job names {@code part}: an identity names its part first. */
    static boolean ofPart(String identity, int part) {
        return identity.startsWith(part + "-");
    }

    /** The instance a job's identity names: its first three numbers. */
    static String instanceOf(String job) {
        return job.substring(0, job.lastIndexOf('-'));
    }

    /** The text cut to at most {@code bytes} bytes of UTF-8, at a character's end. */
    static String cut(String text, int bytes) {
        int used = 0;
        int end = 0;
        while (end < text.length()) {
            int point = text.codePointAt(end);
            int size = point < 0x80 ? 1 : point < 0x800 ? 2 : point < 0x10000 ? 3 : 4;
            if (used + size > bytes) break;
            used += size;
            end += Character.charCount(point);
        }
        return text.substring(0, end);
    }

    /** A data map's form: an object of named items, each an object with a type in text and a value (check 1). */
    static boolean dataMap(JsonNode data) {
        if (!data.isObject()) return false;
        for (JsonNode item : data) {
            if (!item.isObject() || !item.path("type").isTextual() || !item.has("value")) return false;
        }
        return true;
    }
}
