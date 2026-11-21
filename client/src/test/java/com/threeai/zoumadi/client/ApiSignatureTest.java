// Copyright 2026 3eAI Labs Ltd
// SPDX-License-Identifier: Apache-2.0

package com.threeai.zoumadi.client;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The client library's public Java API is its signature file, {@code docs/04_design/api/client-library.signature}.
 * A change to the API changes the file in the same commit; {@code -Dsignature.write=true} writes it.
 */
class ApiSignatureTest {

    @Test
    void thePublicApiIsTheSignatureFile() {
        Path file = Path.of("../docs/04_design/api/client-library.signature");
        if (!Files.exists(file.getParent())) file = Path.of("docs/04_design/api/client-library.signature");
        List<String> api = ApiSignature.of(Path.of("target/classes"), "com.threeai.zoumadi.client");
        assertEquals(List.of(), ApiSignature.differences(api, file));
    }
}
