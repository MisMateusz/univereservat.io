package uni.rooms.panel;

/** Plain entry point so jpackage launches JavaFX through main rather than the Application subclass. */
public final class ServerPanelLauncher {
    private ServerPanelLauncher() {
    }

    public static void main(String[] args) {
        ServerPanel.main(args);
    }
}
