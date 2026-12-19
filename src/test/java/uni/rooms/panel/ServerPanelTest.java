package uni.rooms.panel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ServerPanelTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void persistsGeneratedPasswordWithoutChangingOtherEnvironmentSettings() throws Exception {
        Path envFile = temporaryDirectory.resolve(".env");
        Files.write(envFile, List.of("DB_PASS=keep-this", "TIMETABLE_ADMIN_PASSWORD="));

        assertTrue(ServerPanel.persistEnvironmentValue(envFile, "TIMETABLE_ADMIN_PASSWORD", "test-password"));

        assertEquals("test-password", ServerPanel.readEnvironmentValue(envFile, "TIMETABLE_ADMIN_PASSWORD"));
        assertEquals("DB_PASS=keep-this\nTIMETABLE_ADMIN_PASSWORD=test-password",
                Files.readString(envFile).replace("\r\n", "\n").replaceAll("\\n$", ""));
    }

    @Test
    void keepsAnAlreadyConfiguredPasswordInsteadOfReplacingIt() throws Exception {
        Path envFile = temporaryDirectory.resolve(".env");
        Files.write(envFile, List.of("TIMETABLE_ADMIN_PASSWORD='configured-password'"));

        assertFalse(ServerPanel.persistEnvironmentValue(envFile, "TIMETABLE_ADMIN_PASSWORD", "generated-password"));
        assertEquals("configured-password", ServerPanel.readEnvironmentValue(envFile, "TIMETABLE_ADMIN_PASSWORD"));
    }
}
