package io.github.outcast292.jvmupdater;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KeysTest {

    @TempDir
    Path dir;

    private final KeyPair installer = Signatures.generateKeyPair();
    private final KeyPair next = Signatures.generateKeyPair();

    private static byte[] list(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static Optional<Keys> apply(Keys keys, String text, KeyPair signer) {
        byte[] bytes = list(text);
        return keys.apply(bytes, Signatures.sign(bytes, signer.getPrivate()));
    }

    @Test
    void aListAddsAKeyThenAnotherRevokesTheOldOne() {
        Keys keys = Keys.of(List.of(installer.getPublic()));
        Keys added = apply(keys, "sequence=1\ntrust=" + Signatures.toBase64(next.getPublic()) + "\n", installer).orElseThrow();
        assertEquals(2, added.trusted().size());

        Keys rotated = apply(added, "sequence=2\nrevoke=" + Signatures.toBase64(installer.getPublic()) + "\n", next).orElseThrow();
        assertEquals(List.of(next.getPublic()), rotated.trusted());
        assertEquals(2, rotated.sequence());
    }

    @Test
    void refusesListsOutOfOrderOrSignedByAStranger() {
        Keys keys = Keys.of(List.of(installer.getPublic()));
        String trustNext = "trust=" + Signatures.toBase64(next.getPublic()) + "\n";

        assertTrue(apply(keys, "sequence=2\n" + trustNext, installer).isEmpty(), "a list skipped");
        assertTrue(apply(keys, "sequence=1\n" + trustNext, next).isEmpty(), "signed by a key not trusted yet");
        assertTrue(apply(keys, "sequence=1\npost-install=rm\n", installer).isEmpty(), "unknown line");
        Keys revoked = apply(keys, "sequence=1\n" + trustNext + "revoke=" + Signatures.toBase64(installer.getPublic()) + "\n",
                installer).orElseThrow();
        assertTrue(apply(revoked, "sequence=2\ntrust=" + Signatures.toBase64(installer.getPublic()) + "\n", installer).isEmpty(),
                "a revoked key can't sign the next list");
    }

    @Test
    void loadsTheSavedChainUpToTheFirstGap() throws IOException {
        byte[] first = list("sequence=1\ntrust=" + Signatures.toBase64(next.getPublic()) + "\n");
        Keys.save(dir, 1, first, Signatures.sign(first, installer.getPrivate()));
        byte[] third = list("sequence=3\nrevoke=" + Signatures.toBase64(installer.getPublic()) + "\n");
        Keys.save(dir, 3, third, Signatures.sign(third, next.getPrivate()));

        Keys keys = Keys.load(List.of(installer.getPublic()), dir);

        assertEquals(1, keys.sequence());
        assertEquals(2, keys.trusted().size());
        assertFalse(Keys.load(List.of(installer.getPublic()), dir.resolve("missing")).sequence() > 0);
    }
}
