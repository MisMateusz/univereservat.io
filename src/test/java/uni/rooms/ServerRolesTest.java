package uni.rooms;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ServerRolesTest {
    @Test
    void legacyUserRolesAreMigratedAndCurrentRolesAreLeftAlone() {
        assertTrue(Server.needsUserRoleMigration("enum('user','admin')"));
        assertFalse(Server.needsUserRoleMigration("enum('student','teacher','admin')"));
    }

    @Test
    void publicRegistrationAllowsStudentsAndTeachersButNotAdmins() {
        assertTrue(Server.isRegistrableRole("student"));
        assertTrue(Server.isRegistrableRole("teacher"));
        assertFalse(Server.isRegistrableRole("admin"));
        assertFalse(Server.isRegistrableRole("user"));
    }
}
