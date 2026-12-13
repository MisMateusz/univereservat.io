package uni.rooms;

/**
 * Entry point of the client jar. JavaFX refuses to start from a fat jar when the main class itself
 * extends Application, so the jar's Main-Class is this plain class that just calls ClientApp.
 */
public class Launcher {
    public static void main(String[] args) {
        ClientApp.main(args);
    }
}
