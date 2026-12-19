package uni.rooms.panel;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.beans.property.ReadOnlyStringWrapper;
import javafx.collections.FXCollections;
import javafx.collections.ObservableList;
import javafx.collections.transformation.FilteredList;
import javafx.geometry.Insets;
import javafx.scene.Scene;
import javafx.scene.control.Button;
import javafx.scene.control.ComboBox;
import javafx.scene.control.Hyperlink;
import javafx.scene.control.Label;
import javafx.scene.control.TableCell;
import javafx.scene.control.TableColumn;
import javafx.scene.control.TableView;
import javafx.scene.control.TextField;
import javafx.scene.layout.BorderPane;
import javafx.scene.layout.HBox;
import javafx.scene.layout.Priority;
import javafx.scene.layout.VBox;
import javafx.stage.DirectoryChooser;
import javafx.stage.Stage;

public final class ServerPanel extends Application {
    private static final String ALL_SOURCES = "All sources";
    private static final Pattern ADMIN_CREDENTIALS = Pattern.compile(
            "Created admin account\\s*->\\s*username:\\s*(\\S+)\\s+password:\\s*(\\S+)");

    private record LogEntry(String source, String content) {}
    private record ContainerStatus(String service, String status, String ports) {}

    private final ExecutorService commands = Executors.newSingleThreadExecutor();
    private final ExecutorService logReader = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService statusTimer = Executors.newSingleThreadScheduledExecutor();
    private final AtomicReference<Process> logProcess = new AtomicReference<>();
    private final ObservableList<LogEntry> logEntries = FXCollections.observableArrayList();
    private final FilteredList<LogEntry> visibleLogs = new FilteredList<>(logEntries);
    private final TableView<LogEntry> logs = new TableView<>(visibleLogs);
    private final ComboBox<String> sourceFilter = new ComboBox<>();
    private final ObservableList<ContainerStatus> containerStatuses = FXCollections.observableArrayList();
    private final TableView<ContainerStatus> statusTable = new TableView<>(containerStatuses);
    private final TextField projectDirectory = new TextField();
    private final TextField adminUsername = new TextField("admin");
    private final TextField adminPassword = new TextField();
    private final Label status = new Label("Checking Docker...");
    private Stage stage;

    public static void main(String[] args) {
        launch(args);
    }

    @Override
    public void start(Stage primaryStage) {
        stage = primaryStage;
        Path configured = configuredProjectDirectory();
        projectDirectory.setText(configured.toString());
        projectDirectory.setEditable(false);
        refreshAdminCredentials();

        var choose = new Button("Choose project folder");
        choose.setOnAction(event -> chooseProjectDirectory());
        var directoryBar = new HBox(8, new Label("Compose folder:"), projectDirectory, choose);
        HBox.setHgrow(projectDirectory, Priority.ALWAYS);

        var start = button("Start / Build", "up", "-d", "--build");
        var restart = button("Restart", "restart");
        var stop = button("Stop", "stop");
        var resume = button("Resume", "start");
        var close = new Button("Close panel");
        close.setOnAction(event -> stage.close());
        var controls = new VBox(10, start, restart, stop, resume, close);
        controls.setPadding(new Insets(12));
        controls.setMinWidth(165);

        sourceFilter.getItems().add(ALL_SOURCES);
        sourceFilter.setValue(ALL_SOURCES);
        sourceFilter.setOnAction(event -> applyLogFilter());
        var logToolbar = new HBox(8, new Label("Show logs from:"), sourceFilter);
        var logArea = new VBox(6, logToolbar, createLogTable());
        VBox.setVgrow(logs, Priority.ALWAYS);
        VBox.setVgrow(logArea, Priority.ALWAYS);

        adminUsername.setEditable(false);
        adminPassword.setEditable(false);
        adminPassword.setPromptText("Saved in the project .env file");
        var credentials = new VBox(6,
                new Label("Admin credentials"),
                new Label("Username"),
                adminUsername,
                new Label("Password"),
                adminPassword);
        credentials.setPadding(new Insets(10));
        credentials.setPrefWidth(235);
        credentials.setMinWidth(210);

        var statusHeading = new HBox(8, new Label("Containers:"), status);
        HBox.setHgrow(status, Priority.ALWAYS);
        status.setWrapText(true);
        var containerStatus = new VBox(5, statusHeading, createStatusTable());
        HBox.setHgrow(containerStatus, Priority.ALWAYS);
        var lowerPanel = new HBox(10, credentials, containerStatus);
        lowerPanel.setPadding(new Insets(8, 10, 10, 10));

        var right = new BorderPane(logArea);
        right.setBottom(lowerPanel);
        BorderPane.setMargin(logArea, new Insets(10, 10, 0, 10));
        var workArea = new BorderPane();
        workArea.setLeft(controls);
        workArea.setCenter(right);
        var content = new BorderPane(workArea);
        content.setTop(directoryBar);
        BorderPane.setMargin(directoryBar, new Insets(10));

        primaryStage.setTitle("Room Reservation - Server Panel");
        primaryStage.setScene(new Scene(content, 1120, 720));
        primaryStage.setMinWidth(900);
        primaryStage.setMinHeight(600);
        primaryStage.setOnCloseRequest(event -> shutdownPanel());
        primaryStage.show();

        startLogStream();
        statusTimer.scheduleAtFixedRate(this::refreshStatus, 0, 3, TimeUnit.SECONDS);
    }

    private TableView<LogEntry> createLogTable() {
        var source = new TableColumn<LogEntry, String>("Source");
        source.setCellValueFactory(cell -> new ReadOnlyStringWrapper(cell.getValue().source()));
        source.setPrefWidth(190);
        source.setCellFactory(column -> new TableCell<>() {
            @Override
            protected void updateItem(String item, boolean empty) {
                super.updateItem(item, empty);
                if (empty || item == null) {
                    setGraphic(null);
                    return;
                }
                var link = new Hyperlink(item);
                link.setPadding(Insets.EMPTY);
                link.setOnAction(event -> sourceFilter.setValue(item));
                setGraphic(link);
            }
        });

        var content = new TableColumn<LogEntry, String>("Log message");
        content.setCellValueFactory(cell -> new ReadOnlyStringWrapper(cell.getValue().content()));
        content.setPrefWidth(700);
        logs.getColumns().setAll(List.of(source, content));
        logs.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        logs.setPlaceholder(new Label("No logs received yet."));
        return logs;
    }

    private TableView<ContainerStatus> createStatusTable() {
        var service = new TableColumn<ContainerStatus, String>("Service");
        service.setCellValueFactory(cell -> new ReadOnlyStringWrapper(cell.getValue().service()));
        service.setPrefWidth(150);

        var state = new TableColumn<ContainerStatus, String>("Status");
        state.setCellValueFactory(cell -> new ReadOnlyStringWrapper(cell.getValue().status()));
        state.setPrefWidth(210);

        var ports = new TableColumn<ContainerStatus, String>("Ports");
        ports.setCellValueFactory(cell -> new ReadOnlyStringWrapper(cell.getValue().ports()));
        ports.setPrefWidth(260);

        statusTable.getColumns().setAll(List.of(service, state, ports));
        statusTable.setColumnResizePolicy(TableView.CONSTRAINED_RESIZE_POLICY_FLEX_LAST_COLUMN);
        statusTable.setPlaceholder(new Label("No containers are running."));
        statusTable.setPrefHeight(165);
        statusTable.setMinHeight(110);
        return statusTable;
    }

    private void applyLogFilter() {
        String selected = sourceFilter.getValue();
        visibleLogs.setPredicate(entry -> ALL_SOURCES.equals(selected) || entry.source().equals(selected));
    }

    private Button button(String text, String... arguments) {
        var button = new Button(text);
        button.setMaxWidth(Double.MAX_VALUE);
        button.setOnAction(event -> runCompose(arguments));
        return button;
    }

    private void chooseProjectDirectory() {
        var chooser = new DirectoryChooser();
        chooser.setTitle("Select folder containing docker-compose.yml");
        Path current = projectPath();
        if (Files.isDirectory(current)) chooser.setInitialDirectory(current.toFile());
        var selected = chooser.showDialog(stage);
        if (selected == null) return;
        if (!Files.isRegularFile(selected.toPath().resolve("docker-compose.yml"))) {
            appendLog("Selected folder does not contain docker-compose.yml");
            return;
        }
        projectDirectory.setText(selected.getAbsolutePath());
        refreshAdminCredentials();
        restartLogStream();
        refreshStatus();
    }

    private Path configuredProjectDirectory() {
        String env = System.getenv("ROOMS_PROJECT_DIR");
        if (env != null && !env.isBlank()) return Path.of(env).toAbsolutePath().normalize();
        return Path.of(System.getProperty("user.dir")).toAbsolutePath().normalize();
    }

    private Path projectPath() {
        return Path.of(projectDirectory.getText()).toAbsolutePath().normalize();
    }

    private void runCompose(String... arguments) {
        commands.execute(() -> {
            Path folder = projectPath();
            if (!Files.isRegularFile(folder.resolve("docker-compose.yml"))) {
                appendLog("Cannot run Docker Compose: select the project folder first");
                return;
            }
            appendLog("> docker compose " + String.join(" ", arguments));
            try {
                Process process = new ProcessBuilder(composeCommand(arguments))
                        .directory(folder.toFile())
                        .redirectErrorStream(true)
                        .start();
                readOutput(process);
                int exitCode = process.waitFor();
                appendLog("Compose command exited with code " + exitCode);
                if (exitCode == 0 && List.of(arguments).contains("up")) restartLogStream();
                refreshStatus();
            } catch (IOException e) {
                appendLog("Docker command failed: " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                appendLog("Docker command interrupted");
            }
        });
    }

    private List<String> composeCommand(String... arguments) {
        var command = new java.util.ArrayList<String>();
        command.add("docker");
        command.add("compose");
        command.addAll(List.of(arguments));
        return command;
    }

    private void refreshStatus() {
        commands.execute(() -> {
            Path folder = projectPath();
            if (!Files.isRegularFile(folder.resolve("docker-compose.yml"))) {
                Platform.runLater(() -> status.setText("Select the project folder to show container status"));
                return;
            }
            try {
                Process process = new ProcessBuilder("docker", "compose", "ps",
                        "--format", "{{.Service}}|{{.Status}}|{{.Ports}}")
                        .directory(folder.toFile())
                        .redirectErrorStream(true)
                        .start();
                List<ContainerStatus> rows = new ArrayList<>();
                StringBuilder errors = new StringBuilder();
                try (var reader = new BufferedReader(new InputStreamReader(
                        process.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        String[] fields = line.split("\\|", 3);
                        if (fields.length == 3) {
                            rows.add(new ContainerStatus(fields[0].trim(), fields[1].trim(), fields[2].trim()));
                        } else {
                            errors.append(line).append(System.lineSeparator());
                        }
                    }
                }
                int exitCode = process.waitFor();
                if (exitCode == 0) {
                    Platform.runLater(() -> {
                        containerStatuses.setAll(rows);
                        status.setText(rows.isEmpty() ? "Stack stopped" : rows.size() + " container(s)");
                    });
                    if (!errors.isEmpty()) appendLog("Docker Compose", errors.toString().trim());
                } else {
                    Platform.runLater(() -> status.setText("Docker unavailable or Compose failed"));
                    if (!errors.isEmpty()) appendLog("Docker Compose", errors.toString().trim());
                }
            } catch (IOException e) {
                Platform.runLater(() -> status.setText("Docker unavailable"));
                appendLog("Docker Compose", "Could not read container status: " + e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private void startLogStream() {
        logReader.execute(() -> {
            Path folder = projectPath();
            if (!Files.isRegularFile(folder.resolve("docker-compose.yml"))) return;
            try {
                Process process = new ProcessBuilder("docker", "compose", "logs", "--follow",
                        "--no-color", "--tail=100", "--timestamps")
                        .directory(folder.toFile())
                        .redirectErrorStream(true)
                        .start();
                logProcess.set(process);
                readOutput(process);
            } catch (IOException e) {
                appendLog("Cannot follow logs: " + e.getMessage());
            }
        });
    }

    private void restartLogStream() {
        Process previous = logProcess.getAndSet(null);
        if (previous != null) previous.destroy();
        startLogStream();
    }

    private void readOutput(Process process) throws IOException {
        try (var reader = new BufferedReader(new InputStreamReader(
                process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) appendOutputLine(line);
        }
    }

    private void appendOutputLine(String line) {
        Matcher credentials = ADMIN_CREDENTIALS.matcher(line);
        if (credentials.find()) {
            String username = credentials.group(1);
            String password = credentials.group(2);
            boolean persisted = false;
            try {
                persisted = persistEnvironmentValue(projectPath().resolve(".env"),
                        "TIMETABLE_ADMIN_PASSWORD", password);
            } catch (IOException e) {
                appendLog("Server Panel",
                        "Could not save the generated admin password in .env; it will not be available after closing this panel.");
            }
            boolean saved = persisted;
            Platform.runLater(() -> {
                adminUsername.setText(username);
                adminPassword.setText(password);
            });
            appendLog("Server Panel", saved
                    ? "Admin password saved to the project .env for future restarts."
                    : "Admin credentials are pinned in the lower panel.");
            if (saved) {
                runCompose("up", "-d", "--force-recreate", "timetable-service");
            }
            return;
        }

        int separator = line.indexOf('|');
        if (separator > 0) {
            appendLog(line.substring(0, separator).trim(), line.substring(separator + 1).trim());
        } else {
            appendLog("Docker Compose", line);
        }
    }

    private void appendLog(String line) {
        appendLog("Server Panel", line);
    }

    private void appendLog(String source, String line) {
        Platform.runLater(() -> {
            logEntries.add(new LogEntry(source, line));
            if (!sourceFilter.getItems().contains(source)) sourceFilter.getItems().add(source);
            String selected = sourceFilter.getValue();
            if (selected == null || ALL_SOURCES.equals(selected) || selected.equals(source)) {
                logs.scrollTo(visibleLogs.size() - 1);
            }
            });
    }

    private void refreshAdminCredentials() {
            adminUsername.setText("admin");
            try {
                String password = readEnvironmentValue(projectPath().resolve(".env"), "TIMETABLE_ADMIN_PASSWORD");
                adminPassword.setText(password);
                if (password.isEmpty()) {
                    adminPassword.setPromptText("Created on first start and saved to .env");
                }
            } catch (IOException e) {
                adminPassword.clear();
                adminPassword.setPromptText("Could not read the project .env file");
                appendLog("Server Panel", "Could not read TIMETABLE_ADMIN_PASSWORD from the project .env.");
            }
    }

    static String readEnvironmentValue(Path file, String key) throws IOException {
            if (!Files.isRegularFile(file)) return "";
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String value = environmentValue(line, key);
                if (value != null) return value;
            }
            return "";
    }

    static boolean persistEnvironmentValue(Path file, String key, String value) throws IOException {
            List<String> lines = Files.isRegularFile(file)
                    ? new ArrayList<>(Files.readAllLines(file, StandardCharsets.UTF_8))
                    : new ArrayList<>();
            for (int i = 0; i < lines.size(); i++) {
                String existing = environmentValue(lines.get(i), key);
                if (existing == null) continue;
                if (!existing.isEmpty()) return false;
                lines.set(i, key + "=" + value);
                writeEnvironmentFile(file, lines);
                return true;
            }
            lines.add(key + "=" + value);
            writeEnvironmentFile(file, lines);
            return true;
    }

    private static String environmentValue(String line, String key) {
            String normalized = line.startsWith("\uFEFF") ? line.substring(1) : line;
            String trimmed = normalized.trim();
            String prefix = key + "=";
            if (!trimmed.startsWith(prefix)) return null;
            String value = trimmed.substring(prefix.length()).trim();
            if (value.length() >= 2
                    && ((value.startsWith("\"") && value.endsWith("\""))
                    || (value.startsWith("'") && value.endsWith("'")))) {
                return value.substring(1, value.length() - 1);
            }
            return value;
    }

    private static void writeEnvironmentFile(Path file, List<String> lines) throws IOException {
            Path absolute = file.toAbsolutePath().normalize();
            Path temporary = Files.createTempFile(absolute.getParent(), ".env-", ".tmp");
            try {
                Files.write(temporary, lines, StandardCharsets.UTF_8);
                try {
                    Files.move(temporary, absolute, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                    Files.move(temporary, absolute, StandardCopyOption.REPLACE_EXISTING);
            }
            } finally {
                Files.deleteIfExists(temporary);
            }
    }

    private void shutdownPanel() {
        statusTimer.shutdownNow();
        commands.shutdownNow();
        logReader.shutdownNow();
        Process process = logProcess.getAndSet(null);
        if (process != null) process.destroy();
    }

    @Override
    public void stop() {
        shutdownPanel();
    }
}
