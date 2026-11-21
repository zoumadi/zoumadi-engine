// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.start;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A release of the engine, {@code major.minor.patch}, and the update path between two: from a patch to a newer patch of
 * the same minor, or to the next minor. The release record,
 * {@code eng.release}, names the release that last wrote the broker's records, in the form of {@code
 * api/asyncapi.yaml}.
 */
public record Release(int major, int minor, int patch) {

    /** What the start does with the release record it read. */
    public enum Path {
        /** None was recorded, or the engine's own follows it on the path: the engine writes its own. */
        WRITE,
        /** The engine's own: nothing is written. */
        SAME,
        /** Any other: the start is refused, naming both. */
        REFUSED
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String NUMBER = "(0|[1-9][0-9]{0,8})";
    /** The spec's form; a development build's suffix, such as {@code -SNAPSHOT}, is dropped when the engine reads its own. */
    private static final Pattern FORM = Pattern.compile(NUMBER + "\\." + NUMBER + "\\." + NUMBER + "(-[0-9A-Za-z.-]+)?");

    /** The release in {@code text}, without its development suffix, or null when it is not one. */
    public static Release parse(String text) {
        if (text == null) return null;
        Matcher m = FORM.matcher(text);
        if (!m.matches()) return null;
        return new Release(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)));
    }

    /** The engine's own release, from its JAR; null when it runs from its classes. */
    public static Release own() {
        return parse(Release.class.getPackage().getImplementationVersion());
    }

    /** What the start does when the release record names {@code recorded}, or none. */
    public Path after(Release recorded) {
        if (recorded == null) return Path.WRITE;
        if (equals(recorded)) return Path.SAME;
        boolean newerPatch = major == recorded.major && minor == recorded.minor && patch > recorded.patch;
        boolean nextMinor = major == recorded.major && minor == recorded.minor + 1;
        return newerPatch || nextMinor ? Path.WRITE : Path.REFUSED;
    }

    /** The release record naming {@code release}. */
    public static byte[] record(Release release) {
        try {
            return JSON.writeValueAsBytes(JSON.createObjectNode().put("kind", "release").put("release", release.toString()));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The release a release record names, or null when the record is not in its form. */
    public static Release read(byte[] data) {
        try {
            JsonNode node = JSON.readTree(data);
            if (node == null || !node.isObject() || !"release".equals(node.path("kind").asText())) return null;
            JsonNode release = node.get("release");
            if (release == null || !release.isTextual() || release.asText().contains("-")) return null;
            return parse(release.asText());
        } catch (IOException e) {
            return null;
        }
    }

    @Override
    public String toString() {
        return major + "." + minor + "." + patch;
    }
}
