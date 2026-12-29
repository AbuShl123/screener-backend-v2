package dev.abu.screener_backend.marketdata.adapter.aster;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/** Payloads captured from Aster on 2026-12-29, in {@code src/test/resources/aster/}. */
final class AsterFixtures {

    private AsterFixtures() {
    }

    static String read(String name) {
        try (InputStream in = AsterFixtures.class.getResourceAsStream("/aster/" + name)) {
            if (in == null) throw new IllegalStateException("Missing fixture aster/" + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static List<String> lines(String name) {
        return read(name).lines().toList();
    }
}
