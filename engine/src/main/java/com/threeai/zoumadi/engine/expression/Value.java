// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.expression;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.Locale;

/**
 * A data value as the engine carries it: its type and its JSON value, in that type's form.
 *
 * @param type  one of the types the product carries; null for an item the data does not hold
 * @param value the value, the JSON null when the item is set with none; null for an item the data does not hold
 */
public record Value(String type, JsonNode value) implements Result {

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSZ", Locale.ROOT)
            .withResolverStyle(ResolverStyle.STRICT);

    /** An item the data does not hold. */
    public static final Value MISSING = new Value(null, null);
    /** The null with no type. */
    public static final Value NULL = new Value("Null", NullNode.getInstance());

    public static Value text(String text) {
        return new Value("String", TextNode.valueOf(text));
    }

    /** The value as a job or an instance takes it: an item the data does not hold is the null with no type. */
    public Value carried() {
        return type == null ? NULL : this;
    }

    /** Whether it is the true or false a condition gives. */
    public boolean decides() {
        return kind() == Kind.TRUE_OR_FALSE;
    }

    /** What it is, as a reason names it: "a text", "null", "a missing item". */
    public String words() {
        return kind().words;
    }

    /** The instant a date names, written as {@code yyyy-MM-dd'T'HH:mm:ss.SSSZ}; a day or an hour there is none of is refused. */
    public static Instant date(String text) {
        return OffsetDateTime.parse(text, DATE).toInstant();
    }

    Kind kind() {
        if (type == null) return Kind.MISSING;
        if (value.isNull()) return Kind.NULL;
        return switch (type) {
            case "String" -> Kind.TEXT;
            case "Long" -> Kind.WHOLE;
            case "Double" -> Kind.DECIMAL;
            case "Boolean" -> Kind.TRUE_OR_FALSE;
            case "Date" -> Kind.DATE;
            case "Json" -> Kind.JSON;
            case "Bytes" -> Kind.BYTES;
            default -> throw new IllegalStateException("The product carries no value of this type");
        };
    }

    /** What a value is, as a reason names it. */
    enum Kind {
        TEXT("a text"), WHOLE("a whole number"), DECIMAL("a decimal number"), TRUE_OR_FALSE("true or false"),
        DATE("a date"), JSON("a JSON value"), BYTES("bytes"), NULL("null"), MISSING("a missing item");

        final String words;

        Kind(String words) {
            this.words = words;
        }

        /** Whether it is no value at all: an item set with none, or not held. */
        boolean nothing() {
            return this == NULL || this == MISSING;
        }

        boolean number() {
            return this == WHOLE || this == DECIMAL;
        }
    }
}
