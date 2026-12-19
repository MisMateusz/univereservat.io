package uni.rooms;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class ServerRolesTest {
    @Test
    void legacyUserRolesAreMigratedAndCurrentRolesAreLeftAlone() {
        assertTrue(Server.needsUserRoleMigration("enum('user','admin')"));
        assertFalse(Server.needsUserRoleMigration("enum('student','teacher','admin')"));
    }

    @Test
    void publicTimetableRegistrationIsDisabled() throws Exception {
        try (var listener = new ServerSocket(0);
             var clientSocket = new Socket("127.0.0.1", listener.getLocalPort());
             var serverSocket = listener.accept();
             var output = new PrintWriter(clientSocket.getOutputStream(), true, StandardCharsets.UTF_8);
             var input = new BufferedReader(new InputStreamReader(clientSocket.getInputStream(), StandardCharsets.UTF_8))) {
            var client = new Server.Client(serverSocket);
            var serverThread = new Thread(client);
            serverThread.start();
            output.println("REGISTER\tnew.user\tpassword123");
            String response = input.readLine();
            clientSocket.close();
            serverThread.join(2000);
            assertTrue(response.startsWith("ERR\tRegistration is disabled"));
        }
    }
}
