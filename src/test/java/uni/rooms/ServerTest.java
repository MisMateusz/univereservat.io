package uni.rooms;

import static org.junit.jupiter.api.Assertions.*;

import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;

class ServerTest {
    final LocalDateTime now = LocalDateTime.of(2026, 11, 18, 12, 0);
    final LocalDateTime day = LocalDateTime.of(2026, 11, 19, 0, 0);

    @Test void bookingRules() {
        assertNull(Server.validate(day.withHour(8), 90, now));
        assertNull(Server.validate(day.withHour(7).withMinute(30), 90, now));    // first slot of the day
        assertNull(Server.validate(day.withHour(18).withMinute(15), 180, now));  // ends exactly 21:15
        assertNotNull(Server.validate(day.withHour(18).withMinute(30), 180, now)); // ends 21:30
        assertNotNull(Server.validate(day.plusDays(2).withHour(9), 90, now));    // Saturday
        assertNotNull(Server.validate(day.withHour(8), 60, now));                // not a block
        assertNotNull(Server.validate(day.withHour(7), 90, now));                // before 07:30
                assertNotNull(Server.validate(day.withHour(8).withMinute(10), 90, now)); // off the 15-min grid
        assertNotNull(Server.validate(now.minusHours(1), 90, now));              // in the past
    }

    @Test void passwords() throws Exception {
        String h = Server.hash("secret1");
        assertTrue(Server.check("secret1", h));
        assertFalse(Server.check("secret2", h));
    }
}
