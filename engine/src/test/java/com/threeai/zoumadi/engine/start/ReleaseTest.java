// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: BUSL-1.1

package com.threeai.zoumadi.engine.start;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The update path the start checks against the release record: from a patch to
 * a newer patch of the same minor, or to the next minor; skipping a minor and going back, an older patch among them,
 * are refused.
 */
class ReleaseTest {

    private static final Release OWN = new Release(1, 3, 2);

    @Test
    void aReleaseIsReadWithoutItsDevelopmentSuffix() {
        assertEquals(new Release(0, 1, 0), Release.parse("0.1.0-SNAPSHOT"));
        assertEquals(new Release(1, 12, 3), Release.parse("1.12.3"));
        assertEquals("1.12.3", Release.parse("1.12.3").toString());
        for (String wrong : new String[] {null, "", "development", "1.2", "1.2.3.4", "01.2.3", "1.2.x", "-1.2.3",
                "1.2.3-", "99999999999.0.0"}) {
            assertNull(Release.parse(wrong), wrong);
        }
    }

    @Test
    void withNoRecordOrOneItFollowsOnThePathTheEngineWritesItsOwn() {
        assertEquals(Release.Path.WRITE, OWN.after(null), "no release record yet");
        assertEquals(Release.Path.WRITE, OWN.after(new Release(1, 3, 0)), "a newer patch of the same minor");
        assertEquals(Release.Path.WRITE, OWN.after(new Release(1, 2, 7)), "the next minor, from any patch");
        assertEquals(Release.Path.SAME, OWN.after(new Release(1, 3, 2)), "its own: nothing is written");
    }

    @Test
    void anyOtherRecordedReleaseStopsTheStart() {
        for (Release recorded : List.of(new Release(1, 3, 3), new Release(1, 4, 0), new Release(2, 0, 0),
                new Release(1, 1, 9), new Release(0, 3, 2), new Release(0, 9, 9))) {
            assertEquals(Release.Path.REFUSED, OWN.after(recorded), recorded.toString());
        }
    }

    @Test
    void theRecordIsInTheSpecsFormAndOneOutOfItIsReadAsNone() {
        byte[] record = Release.record(OWN);
        assertEquals("{\"kind\":\"release\",\"release\":\"1.3.2\"}", new String(record, StandardCharsets.UTF_8));
        assertEquals(OWN, Release.read(record));
        for (String wrong : List.of("", "{}", "[]", "{\"kind\":\"release\"}", "{\"kind\":\"head\",\"release\":\"1.3.2\"}",
                "{\"kind\":\"release\",\"release\":\"1.3\"}", "{\"kind\":\"release\",\"release\":132}")) {
            assertNull(Release.read(wrong.getBytes(StandardCharsets.UTF_8)), wrong);
        }
    }
}
