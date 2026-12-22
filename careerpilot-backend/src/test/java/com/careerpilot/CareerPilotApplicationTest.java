package com.careerpilot;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class CareerPilotApplicationTest {
    @TempDir Path root;
    private static final String PROPERTY = "careerpilot.test.fixture";

    @Test
    void resolvesParentEnv() throws IOException {
        Path file = Files.createFile(root.resolve(".env"));
        assertEquals(file, CareerPilotApplication.findDotEnvPath(root.resolve("backend")));
    }

    @Test
    void loadsFixture() throws IOException {
        checkProperty(null, "gemini-3.5-flash-lite");
    }

    @Test
    void preservesExistingProperty() throws IOException {
        checkProperty("existing", "existing");
    }

    private void checkProperty(String initial, String expected) throws IOException {
        Path file = Files.writeString(root.resolve(".env"), PROPERTY + "=gemini-3.5-flash-lite");
        String previous = System.clearProperty(PROPERTY);
        try {
            if (initial != null) System.setProperty(PROPERTY, initial);
            CareerPilotApplication.loadDotEnv(file);
            assertEquals(expected, System.getProperty(PROPERTY));
        } finally {
            if (previous == null) System.clearProperty(PROPERTY);
            else System.setProperty(PROPERTY, previous);
        }
    }
}
