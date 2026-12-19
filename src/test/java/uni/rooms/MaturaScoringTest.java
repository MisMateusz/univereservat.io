package uni.rooms;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class MaturaScoringTest {
    @Test
    void appliesOnlyIncludedFacultyCoefficientsAndReportsMaximum() {
        var rules = List.of(
                new MaturaScoring.SubjectRule(1, "Mathematics", "extended", 1.5, true, true),
                new MaturaScoring.SubjectRule(2, "English", "basic", 0.5, true, false),
                new MaturaScoring.SubjectRule(3, "Physics", "extended", 4, false, false));

        var result = MaturaScoring.calculate(rules, Map.of(1L, "80", 2L, "60", 3L, "100"));

        assertEquals(150, result.points(), 0.001);
        assertEquals(200, result.maximum(), 0.001);
        assertEquals(2, result.exams().size());
    }

    @Test
    void requiresRequiredResultsAndRejectsPercentagesOutsideRange() {
        var required = new MaturaScoring.SubjectRule(1, "Mathematics", "extended", 1, true, true);

        assertThrows(IllegalArgumentException.class,
                () -> MaturaScoring.calculate(List.of(required), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> MaturaScoring.calculate(List.of(required), Map.of(1L, "100.1")));
    }

    @Test
    void generatedStudentPasswordsUseTheTimetableHashFormat() throws Exception {
        String encoded = RecruitmentService.hash("temporary-account-password");
        org.junit.jupiter.api.Assertions.assertTrue(Server.check("temporary-account-password", encoded));
    }

    @Test
    void generatedUniversityEmailUsesNormalizedNameAndDomain() {
        assertEquals("jan.kowalski@universitat.io", RecruitmentService.universityEmail("Jan Kowalski"));
        assertEquals("maria.wisniewska@universitat.io", RecruitmentService.universityEmail("Maria Wiśniewska"));
    }

    @Test
    void acceptsValidEmailsAndRejectsMalformedOrOverlongAddresses() {
        assertEquals(true, RecruitmentService.validEmail("student@example.edu"));
        assertEquals(false, RecruitmentService.validEmail("student..name@example.edu"));
        assertEquals(false, RecruitmentService.validEmail("student@-example.edu"));
        assertEquals(false, RecruitmentService.validEmail("a".repeat(65) + "@example.edu"));
        assertEquals(false, RecruitmentService.validEmail("a".repeat(64) + "@" + "b.".repeat(96) + "com"));
    }

    @Test
    void encryptedQueuedPasswordRoundTrips() throws Exception {
        byte[] key = new byte[32];
        RecruitmentService.RANDOM.nextBytes(key);

        byte[][] encrypted = RecruitmentService.encrypt(key, "temporary-password");

        assertEquals("temporary-password", RecruitmentService.decrypt(key, encrypted[0], encrypted[1]));
    }

    @Test
    void campusUpdateProtocolPreservesUnicodeAndMultilineMessages() {
        String title = "Dzień otwarty";
        String body = "Welcome to campus.\nPlease use the north entrance.";
        String eventAt = "2026-12-20T12:30";
        String row = "4|event|" + ClientApp.encodeField(title) + "|"
                + ClientApp.encodeField(body) + "|" + ClientApp.encodeField(eventAt);

        ClientApp.CampusUpdate update = ClientApp.CampusUpdate.parse(row);

        assertEquals(title, update.title());
        assertEquals(body, update.body());
        assertEquals(java.time.LocalDateTime.parse(eventAt), update.eventAt());
    }
}
