package io.github.outcast292.jvmupdater;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlatformTest {

    @Test
    void namesTheUsualMachines() {
        assertEquals("linux-x64", Platform.of("Linux", "amd64"));
        assertEquals("windows-x64", Platform.of("Windows 11", "amd64"));
        assertEquals("mac-aarch64", Platform.of("Mac OS X", "aarch64"));
        assertEquals("linux-aarch64", Platform.of("Linux", "arm64"));
        assertEquals("mac-x64", Platform.of("Mac OS X", "x86_64"));
    }

    @Test
    void theCurrentPlatformIsAValidManifestValue() {
        assertTrue(Platform.current().matches("[a-z0-9]+-[a-z0-9_]+"), Platform.current());
    }
}
