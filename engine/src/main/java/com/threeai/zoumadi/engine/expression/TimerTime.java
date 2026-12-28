// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.expression;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A timer event's time: a duration or a date, by its place in the file, and a constant or one whole expression. It is
 * read once and worked out on the data and from the moment it is given, and reads no clock.
 *
 * @param place      whether it is a duration or a date
 * @param text       the text the workflow wrote, the space around it left out
 * @param expression whether the text is an expression, and no constant
 * @param node       the expression, or the constant's text
 */
public record TimerTime(Place place, String text, boolean expression, Node node) {

    /** Where the file writes a time. */
    public enum Place {
        DURATION, DATE
    }

    /** What a text gives: the time, or why it is refused. */
    public sealed interface Read permits Accepted, Unsupported, OutOfForm {
    }

    public record Accepted(TimerTime time) implements Read {
    }

    /** The text holds an expression the language does not have, or one beside other text. */
    public record Unsupported(Expression.Refused why) implements Read {
    }

    /** The text is a constant that is not in the form of its place. */
    public record OutOfForm() implements Read {
    }

    /** What a time leads to: a moment, or {@link NoValue} when it is not usable. */
    public sealed interface Moment permits At, NoValue {
    }

    public record At(Instant instant) implements Moment {
    }

    private static final String WHOLE = "([0-9]{1,9})";
    private static final Pattern DURATION = Pattern.compile("(-)?P(?=[0-9T])(?:" + WHOLE + "Y)?(?:" + WHOLE + "M)?(?:"
            + WHOLE + "W)?(?:" + WHOLE + "D)?(?:T(?=[0-9])(?:" + WHOLE + "H)?(?:" + WHOLE + "M)?(?:" + WHOLE
            + "(?:\\.([0-9]{1,9}))?S)?)?");
    private static final Pattern DATE = Pattern.compile("([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{2}):([0-9]{2})"
            + "(?::([0-9]{2})(?:\\.([0-9]{1,9}))?)?(?:Z|([+-])([0-9]{2})(?::?([0-9]{2}))?)");

    /** The last moment a time may lead to, and the earliest the calendar counts. */
    private static final Instant LAST = Instant.parse("9999-12-31T23:59:59.999999999Z");
    private static final Instant EARLIEST = LocalDateTime.MIN.toInstant(ZoneOffset.UTC);

    private static final NoValue PAST_THE_LAST = new NoValue("leads past the year 9999");
    private static final NoValue OTHER_TEXT = new NoValue("gave a text in another form");

    /** Reads the text of a time. A constant that leads past the last moment is read: only working it out tells. */
    public static Read read(Place place, String written) {
        String text = written.strip();
        if (text.contains("${") || text.contains("#{")) {
            return switch (Expression.condition(text)) {
                case Expression.Accepted accepted ->
                        new Accepted(new TimerTime(place, text, true, accepted.node()));
                case Expression.Refused refused -> new Unsupported(refused);
            };
        }
        boolean inForm = place == Place.DURATION ? DURATION.matcher(text).matches() : date(text) != null;
        if (!inForm) return new OutOfForm();
        return new Accepted(new TimerTime(place, text, false, new Node.Constant(Value.text(text))));
    }

    /**
     * The moment it leads to.
     *
     * @param start the moment a duration runs from; a date does not read it
     * @param data  the data an expression is worked out on
     */
    public Moment from(Instant start, WorkOut.Lookup data) {
        Result result = WorkOut.of(node, data);
        if (!(result instanceof Value value)) return (NoValue) result;
        return switch (value.kind()) {
            case TEXT -> {
                String given = value.value().textValue().strip();
                yield place == Place.DURATION ? after(start, given) : named(date(given));
            }
            case DATE -> place == Place.DATE ? within(Value.date(value.value().textValue())) : gave(value);
            default -> gave(value);
        };
    }

    private static NoValue gave(Value value) {
        return new NoValue("gave " + value.words());
    }

    private static Moment named(Instant date) {
        return date == null ? OTHER_TEXT : within(date);
    }

    /**
     * The moment a duration leads to on the calendar in UTC: its years and months together, then its weeks and days, then
     * its time, each on the last one's result. A day the month does not have is the month's last.
     */
    private static Moment after(Instant start, String duration) {
        Matcher parts = DURATION.matcher(duration);
        if (!parts.matches()) return OTHER_TEXT;
        int sign = parts.group(1) == null ? 1 : -1;
        long months = part(parts, 2) * 12 + part(parts, 3);
        long days = part(parts, 4) * 7 + part(parts, 5);
        long seconds = part(parts, 6) * 3600 + part(parts, 7) * 60 + part(parts, 8);
        try {
            return within(LocalDateTime.ofInstant(start, ZoneOffset.UTC).plusMonths(sign * months).plusDays(sign * days)
                    .plusSeconds(sign * seconds).plusNanos(sign * (long) nanos(parts.group(9))).toInstant(ZoneOffset.UTC));
        } catch (DateTimeException e) {
            // A step left the calendar's years, and the next ones go the same way.
            return sign > 0 ? PAST_THE_LAST : new At(EARLIEST);
        }
    }

    private static Moment within(Instant moment) {
        if (moment.isAfter(LAST)) return PAST_THE_LAST;
        return new At(moment.isBefore(EARLIEST) ? EARLIEST : moment);
    }

    /** The moment a date's text names, null when it is not in its form or names a day, an hour or an offset there is none of. */
    private static Instant date(String text) {
        Matcher parts = DATE.matcher(text);
        if (!parts.matches()) return null;
        int offsetMinutes = (int) (part(parts, 9) * 60 + part(parts, 10));
        if (part(parts, 10) > 59 || offsetMinutes > 18 * 60) return null;
        try {
            return LocalDateTime.of((int) part(parts, 1), (int) part(parts, 2), (int) part(parts, 3), (int) part(parts, 4),
                            (int) part(parts, 5), (int) part(parts, 6), nanos(parts.group(7)))
                    .toInstant(ZoneOffset.ofTotalSeconds(("-".equals(parts.group(8)) ? -60 : 60) * offsetMinutes));
        } catch (DateTimeException e) {
            return null;
        }
    }

    private static long part(Matcher parts, int group) {
        return parts.group(group) == null ? 0 : Long.parseLong(parts.group(group));
    }

    /** The nanoseconds of the digits after a second's point. */
    private static int nanos(String digits) {
        return digits == null ? 0 : Integer.parseInt((digits + "000000000").substring(0, 9));
    }
}
