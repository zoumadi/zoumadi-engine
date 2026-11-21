// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.worker;

import com.threeai.zoumadi.client.NotAccepted;
import com.threeai.zoumadi.client.NotKnown;
import com.threeai.zoumadi.client.Outcome;
import io.nats.client.impl.Headers;

/** Sends a worker's command and returns its outcome once the engine has decided it. */
@FunctionalInterface
interface Reporter {

    /**
     * @param part    the job's part, whose commands' room takes the command
     * @param headers the trace its program gave; null for none
     */
    Outcome report(int part, String subject, byte[] body, Headers headers)
            throws NotAccepted, NotKnown, InterruptedException;
}
