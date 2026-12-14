package uni.rooms;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.*;
import java.net.Socket;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.*;
import javafx.application.Application;
import javafx.application.Platform;
import javafx.geometry.Insets;
import javafx.geometry.Pos;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.scene.shape.Line;
import javafx.stage.Stage;

public class ClientApp extends Application {
    enum GroupBy {
        CLASS("Class"),
        ROOM("Room"),
        TEACHER("Teacher");

        final String label;
        GroupBy(String label) { this.label = label; }
        @Override public String toString() { return label; }
    }

    record Room(int id, String name, int seats) {
        static Room parse(String s) {
            var p = s.split("\\|");
            return new Room(Integer.parseInt(p[0]), p[1], Integer.parseInt(p[2]));
        }
        @Override public String toString() { return name + " (" + seats + " seats)"; }
    }

    record ClassGroup(int id, String name) {
        static ClassGroup parse(String s) {
            var p = s.split("\\|");
            return new ClassGroup(Integer.parseInt(p[0]), p[1]);
        }
        @Override public String toString() { return name; }
    }

    record Teacher(int id, String fullName) {
        static Teacher parse(String s) {
            var p = s.split("\\|");
            return new Teacher(Integer.parseInt(p[0]), p[1]);
        }
        @Override public String toString() { return fullName; }
    }

    record Booking(
            int id,
            String room,
            String user,
            String subject,
            String classGroup,
            String teacher,
            LocalDateTime start,
            LocalDateTime end,
            boolean series
    ) {
        static Booking parse(String s) {
            var p = s.split("\\|", -1);
            return new Booking(
                    Integer.parseInt(p[0]),
                    p[1],
                    p[2],
                    p[3],
                    p[4],
                    p[5],
                    LocalDateTime.parse(p[6]),
                    LocalDateTime.parse(p[7]),
                    p[8].equals("1")
            );
        }
    }

    static final LocalTime OPEN = LocalTime.of(7, 30), CLOSE = LocalTime.of(21, 15);
    static final int[] BLOCKS = {90, 135, 180}; // 1:30, 2:15, 3:00
    static final int PX = 14; // pixels per 15-minute slot (56 px per hour)
    static final int SLOTS = (int) (Duration.between(OPEN, CLOSE).toMinutes() / 15);
    static final String ALL_FILTER = "All";

    static final String HOST = System.getenv().getOrDefault("ROOMS_HOST", "localhost");
    static final int PORT = Integer.parseInt(System.getenv().getOrDefault("ROOMS_PORT", "5555"));

    static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("H:mm", Locale.ENGLISH);
    static final DateTimeFormatter HEAD = DateTimeFormatter.ofPattern("EEE d", Locale.ENGLISH);
    static final DateTimeFormatter SLOT = DateTimeFormatter.ofPattern("EEE d MMM, H:mm", Locale.ENGLISH);
    static final DateTimeFormatter D_M = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH);
    static final DateTimeFormatter D_M_Y = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);
    static final DateTimeFormatter LONG_DAY = DateTimeFormatter.ofPattern("EEEE, d MMM yyyy", Locale.ENGLISH);
    static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH);

    Stage stage;
    BorderPane root;
    volatile PrintWriter out;
    String user;
    String userRole;
    boolean admin;
    boolean dark = true;
    LocalDate anchor = normalize(LocalDate.now());
    String view = "WEEK";

    List<Room> rooms = List.of();
    List<ClassGroup> classGroups = List.of();
    List<Teacher> teachers = List.of();
    List<Booking> bookings = List.of();

    Dialog<Void> loginDlg;
    Label loginMsg;
    ListView<Room> freeList; // non-null while the free-room dialog is open

    final ToggleGroup viewGroup = new ToggleGroup();
    final ComboBox<GroupBy> groupByBox = new ComboBox<>();
    final ComboBox<String> targetFilter = new ComboBox<>();
    final Label title = new Label(), who = new Label(), status = new Label();
    final Button auth = new Button("Log in"), configureBtn = new Button("Configure");
    final ToggleButton themeSwitch = new ToggleButton("Dark");
    final ScrollPane center = new ScrollPane();

    public static void main(String[] args) { launch(args); }

    @Override public void start(Stage s) {
        stage = s;
        var prev = new Button("<");
        var today = new Button("Today");
        var next = new Button(">");
        prev.setOnAction(e -> shift(-1));
        next.setOnAction(e -> shift(1));
        today.setOnAction(e -> { anchor = normalize(LocalDate.now()); changed(); });
        title.getStyleClass().add("title");

        var views = new HBox();
        var names = List.of("Month", "Week", "Day");
        for (int i = 0; i < 3; i++) {
            var b = new ToggleButton(names.get(i));
            b.setUserData(names.get(i).toUpperCase(Locale.ROOT));
            b.setToggleGroup(viewGroup);
            b.getStyleClass().add(i == 0 ? "left-pill" : i == 1 ? "center-pill" : "right-pill");
            b.setSelected(i == 1);
            views.getChildren().add(b);
        }
        viewGroup.selectedToggleProperty().addListener((o, old, now) -> {
            if (now == null) old.setSelected(true);
            else { view = (String) now.getUserData(); changed(); }
        });

        groupByBox.getItems().setAll(GroupBy.CLASS, GroupBy.ROOM, GroupBy.TEACHER);
        groupByBox.setValue(GroupBy.CLASS); // default: divide by class
        groupByBox.setOnAction(e -> { rebuildFilterOptions(); render(); });

        targetFilter.setOnAction(e -> render());

        auth.setOnAction(e -> { if (user == null) showLogin(); else send("LOGOUT"); });
        configureBtn.setOnAction(e -> showConfigure());
        configureBtn.setVisible(false);
        configureBtn.managedProperty().bind(configureBtn.visibleProperty());
        status.setWrapText(true);
        status.setMaxWidth(Double.MAX_VALUE);

        var freeBtn = new Button("Free rooms");
        freeBtn.setOnAction(e -> showFreeRooms());

        themeSwitch.getStyleClass().add("theme-switch");
        themeSwitch.setSelected(!dark);
        updateThemeSwitchText();
        themeSwitch.setOnAction(e -> {
            dark = !themeSwitch.isSelected();
            updateThemeSwitchText();
            applyTheme();
        });

        var sp1 = new Region();
        var sp2 = new Region();
        HBox.setHgrow(sp1, Priority.ALWAYS);
        HBox.setHgrow(sp2, Priority.ALWAYS);
        var bar = new HBox(8, prev, today, next, title, sp1, groupByBox, targetFilter, views, sp2,
                who, freeBtn, configureBtn, auth, themeSwitch);
        bar.setAlignment(Pos.CENTER_LEFT);
        bar.getStyleClass().add("toolbar");
        status.getStyleClass().add("status");
        center.setFitToWidth(true);

        root = new BorderPane(center);
        root.setTop(bar);
        root.setBottom(status);
        var scene = new Scene(root, 1220, 780);
        scene.getStylesheets().add(css("/app.css"));
        applyTheme();
        rebuildFilterOptions();
        stage.setScene(scene);
        stage.setMinWidth(1080);
        stage.setTitle("University Timetable & Reservations");
        stage.show();
        render();

        var t = new Thread(this::connectionLoop);
        t.setDaemon(true);
        t.start();
    }

    void updateThemeSwitchText() {
        themeSwitch.setText(dark ? "Dark" : "Light");
    }

    String css(String name) { return getClass().getResource(name).toExternalForm(); }

    void applyTheme() {
        var sheets = root.getScene().getStylesheets();
        sheets.remove(css("/dark.css"));
        if (dark) sheets.add(css("/dark.css"));
    }

    void connectionLoop() {
        while (true) {
            try (var s = new Socket(HOST, PORT)) {
                var w = new PrintWriter(new OutputStreamWriter(s.getOutputStream(), UTF_8), true);
                var in = new BufferedReader(new InputStreamReader(s.getInputStream(), UTF_8));
                out = w;
                Platform.runLater(this::onConnected);
                String line;
                while ((line = in.readLine()) != null) {
                    String[] f = line.split("\t", -1);
                    Platform.runLater(() -> onMessage(f));
                }
            } catch (IOException ignored) { }
            out = null;
            Platform.runLater(this::onDisconnected);
            try { Thread.sleep(3000); } catch (InterruptedException e) { return; }
        }
    }

    void send(String line) {
        var w = out;
        if (w == null) status.setText("Not connected to the server");
        else w.println(line);
    }

    void onConnected() {
        user = null;
        userRole = null;
        admin = false;
        updateAuth();
        status.setText("");
        refresh();
    }

    void onDisconnected() {
        user = null;
        userRole = null;
        admin = false;
        updateAuth();
        status.setText("Server unreachable (" + HOST + ":" + PORT + "), retrying...");
    }

    void onMessage(String[] f) {
        switch (f[0]) {
            case "CHANGED" -> refresh();
            case "LOGGED" -> {
                userRole = f[1];
                admin = userRole.equals("admin");
                user = f[2];
                updateAuth();
                render();
                if (loginDlg != null) loginDlg.close();
            }
            case "LOGGEDOUT" -> { user = null; userRole = null; admin = false; updateAuth(); render(); }
            case "OK", "ERR" -> {
                if (loginDlg != null) loginMsg.setText(f[1]);
                else {
                    status.setText(f[1]);
                    if (freeList != null) freeList.setPlaceholder(new Label(f[1]));
                }
            }
            case "ROOMS" -> {
                rooms = Arrays.stream(f).skip(1).map(Room::parse).toList();
                rebuildFilterOptions();
                render();
            }
            case "CLASSES" -> {
                classGroups = Arrays.stream(f).skip(1).map(ClassGroup::parse).toList();
                rebuildFilterOptions();
                render();
            }
            case "TEACHERS" -> {
                teachers = Arrays.stream(f).skip(1).map(Teacher::parse).toList();
                rebuildFilterOptions();
                render();
            }
            case "BOOKINGS" -> {
                bookings = Arrays.stream(f).skip(1).map(Booking::parse).toList();
                rebuildFilterOptions();
                render();
            }
            case "FREEROOMS" -> {
                if (freeList != null) freeList.getItems().setAll(Arrays.stream(f).skip(1).map(Room::parse).toList());
            }
            default -> { }
        }
    }

    void rebuildFilterOptions() {
        String prevSel = targetFilter.getValue();
        Set<String> options = new TreeSet<>();
        GroupBy mode = groupByBox.getValue() == null ? GroupBy.CLASS : groupByBox.getValue();

        switch (mode) {
            case CLASS -> {
                for (var cg : classGroups) options.add(cg.name());
                for (var b : bookings) if (!b.classGroup().isBlank()) options.add(b.classGroup());
            }
            case ROOM -> {
                for (var r : rooms) options.add(r.name());
                for (var b : bookings) options.add(b.room());
            }
            case TEACHER -> {
                for (var t : teachers) options.add(t.fullName());
                for (var b : bookings) if (!b.teacher().isBlank()) options.add(b.teacher());
            }
        }

        List<String> items = new ArrayList<>();
        items.add(ALL_FILTER);
        items.addAll(options);

        var oldHandler = targetFilter.getOnAction();
        targetFilter.setOnAction(null);
        targetFilter.getItems().setAll(items);
        if (prevSel != null && items.contains(prevSel)) {
            targetFilter.setValue(prevSel);
        } else {
            targetFilter.setValue(ALL_FILTER);
        }
        targetFilter.setOnAction(oldHandler);
    }

    boolean matchesFilter(Booking b) {
        String sel = targetFilter.getValue();
        if (sel == null || ALL_FILTER.equals(sel)) return true;
        GroupBy mode = groupByBox.getValue() == null ? GroupBy.CLASS : groupByBox.getValue();
        return switch (mode) {
            case CLASS -> b.classGroup().equals(sel);
            case ROOM -> b.room().equals(sel);
            case TEACHER -> b.teacher().equals(sel);
        };
    }

    void updateAuth() {
        who.setText(user == null ? "" : user + " (" + userRole + ")");
        auth.setText(user == null ? "Log in" : "Log out");
        configureBtn.setVisible(admin);
    }

    // ---------- Polish public holidays ----------
    static Set<LocalDate> polishHolidays(int year) {
        Set<LocalDate> days = new HashSet<>(Set.of(
                LocalDate.of(year, 1, 1),   // Nowy Rok
                LocalDate.of(year, 1, 6),   // Trzech Króli
                LocalDate.of(year, 5, 1),   // Święto Pracy
                LocalDate.of(year, 5, 3),   // Święto Konstytucji 3 Maja
                LocalDate.of(year, 8, 15),  // Wniebowzięcie NMP
                LocalDate.of(year, 11, 1),  // Wszystkich Świętych
                LocalDate.of(year, 11, 11), // Narodowe Święto Niepodległości
                LocalDate.of(year, 12, 25), // Boże Narodzenie I
                LocalDate.of(year, 12, 26)  // Boże Narodzenie II
        ));
        LocalDate easter = easterSunday(year);
        days.add(easter.plusDays(1));  // Poniedziałek Wielkanocny
        days.add(easter.plusDays(60)); // Boże Ciało
        return days;
    }

    static LocalDate easterSunday(int year) {
        int a = year % 19;
        int b = year / 100;
        int c = year % 100;
        int d = b / 4;
        int e = b % 4;
        int f = (b + 8) / 25;
        int g = (b - f + 1) / 3;
        int h = (19 * a + b - d - g + 15) % 30;
        int i = c / 4;
        int k = c % 4;
        int l = (32 + 2 * e + 2 * i - h - k) % 7;
        int m = (a + 11 * h + 22 * l) / 451;
        int month = (h + l - 7 * m + 114) / 31;
        int day = ((h + l - 7 * m + 114) % 31) + 1;
        return LocalDate.of(year, month, day);
    }

    static String holidayName(LocalDate d) {
        int y = d.getYear();
        if (d.equals(LocalDate.of(y, 1, 1))) return "New Year's Day";
        if (d.equals(LocalDate.of(y, 1, 6))) return "Epiphany";
        if (d.equals(easterSunday(y).plusDays(1))) return "Easter Monday";
        if (d.equals(LocalDate.of(y, 5, 1))) return "Labour Day";
        if (d.equals(LocalDate.of(y, 5, 3))) return "Constitution Day";
        if (d.equals(easterSunday(y).plusDays(60))) return "Corpus Christi";
        if (d.equals(LocalDate.of(y, 8, 15))) return "Assumption Day";
        if (d.equals(LocalDate.of(y, 11, 1))) return "All Saints' Day";
        if (d.equals(LocalDate.of(y, 11, 11))) return "Independence Day";
        if (d.equals(LocalDate.of(y, 12, 25))) return "Christmas Day";
        if (d.equals(LocalDate.of(y, 12, 26))) return "2nd Day of Christmas";
        return null;
    }

    static boolean isHoliday(LocalDate d) {
        return polishHolidays(d.getYear()).contains(d);
    }

    // ---------- dates and navigation ----------
    static LocalDate normalize(LocalDate d) {
        return d.getDayOfWeek().getValue() >= 6 ? d.with(TemporalAdjusters.next(DayOfWeek.MONDAY)) : d;
    }

    static LocalDate weekStart(LocalDate d) {
        return normalize(d).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
    }

    List<LocalDate> monthMondays() {
        var ym = YearMonth.from(anchor);
        var list = new ArrayList<LocalDate>();
        for (var m = weekStart(ym.atDay(1)); !m.isAfter(ym.atEndOfMonth()); m = m.plusWeeks(1)) list.add(m);
        return list;
    }

    LocalDate[] range() {
        return switch (view) {
            case "DAY" -> new LocalDate[] {anchor, anchor};
            case "MONTH" -> {
                var ms = monthMondays();
                yield new LocalDate[] {ms.get(0), ms.get(ms.size() - 1).plusDays(4)};
            }
            default -> {
                var m = weekStart(anchor);
                yield new LocalDate[] {m, m.plusDays(4)};
            }
        };
    }

    void shift(int dir) {
        anchor = switch (view) {
            case "DAY" -> {
                var d = anchor.plusDays(dir);
                while (d.getDayOfWeek().getValue() >= 6) d = d.plusDays(dir);
                yield d;
            }
            case "MONTH" -> normalize(anchor.plusMonths(dir).withDayOfMonth(1));
            default -> anchor.plusWeeks(dir);
        };
        changed();
    }

    void changed() { refresh(); render(); }

    void refresh() {
        var r = range();
        send("ROOMS");
        send("CLASSES");
        send("TEACHERS");
        send("LIST\t" + r[0] + "\t" + r[1]);
    }

    // ---------- drawing (07:30-21:15 range, whole-hour labels on axis) ----------
    void render() {
        switch (view) {
            case "MONTH" -> {
                title.setText(YearMonth.from(anchor).format(MONTH));
                center.setContent(monthView());
            }
            case "DAY" -> {
                title.setText(anchor.format(LONG_DAY));
                center.setContent(timetable(List.of(anchor)));
            }
            default -> {
                var m = weekStart(anchor);
                title.setText(m.format(D_M) + " - " + m.plusDays(4).format(D_M_Y));
                center.setContent(timetable(List.of(m, m.plusDays(1), m.plusDays(2), m.plusDays(3), m.plusDays(4))));
            }
        }
    }

    Node timetable(List<LocalDate> days) {
        var grid = new GridPane();
        grid.getColumnConstraints().add(new ColumnConstraints(42));
        var axis = new Pane();
        axis.setMinHeight(SLOTS * PX);
        axis.setPrefHeight(SLOTS * PX);

        // Whole hour labels (8, 9, 10 ... 21) aligned to each exact hour mark
        for (int hour = 8; hour <= 21; hour++) {
            int s = (int) (Duration.between(OPEN, LocalTime.of(hour, 0)).toMinutes() / 15);
            var l = new Label(String.valueOf(hour));
            l.getStyleClass().add("axis-label");
            l.setLayoutX(8);
            l.setLayoutY(s * PX - 7);
            axis.getChildren().add(l);
        }
        grid.add(axis, 0, 1);

        for (int i = 0; i < days.size(); i++) {
            var d = days.get(i);
            var cc = new ColumnConstraints();
            cc.setHgrow(Priority.ALWAYS);
            cc.setMinWidth(0);
            cc.setPrefWidth(130);
            grid.getColumnConstraints().add(cc);

            String hName = holidayName(d);
            var head = new Label(d.format(HEAD) + (hName != null ? " · " + hName : ""));
            head.getStyleClass().add("day-head");
            if (hName != null) head.getStyleClass().add("holiday-head");
            head.setMaxWidth(Double.MAX_VALUE);
            head.setAlignment(Pos.CENTER);
            if (d.equals(LocalDate.now())) head.getStyleClass().add("today");
            grid.add(head, i + 1, 0);
            grid.add(dayColumn(d), i + 1, 1);
        }
        return grid;
    }

    static int slot(double y) {
        return Math.max(0, Math.min(SLOTS - 1, (int) (y / PX)));
    }

    Pane dayColumn(LocalDate d) {
        var col = new Pane();
        col.getStyleClass().add("day-col");
        boolean holiday = isHoliday(d);
        if (holiday) col.getStyleClass().add("holiday-col");

        col.setMinHeight(SLOTS * PX);
        col.setPrefHeight(SLOTS * PX);

        // Grid lines at top (07:30), every whole hour (08:00..21:00), and bottom (21:15)
        for (int s = 0; s <= SLOTS; s++) {
            LocalTime t = OPEN.plusMinutes(15L * s);
            if (s != 0 && s != SLOTS && t.getMinute() != 0) continue;
            var ln = new Line(0, s * PX, 0, s * PX);
            ln.endXProperty().bind(col.widthProperty());
            ln.getStyleClass().add("grid-line");
            ln.setMouseTransparent(true);
            col.getChildren().add(ln);
        }

        if (holiday) {
            var hLbl = new Label("Day off — " + holidayName(d));
            hLbl.getStyleClass().add("holiday-badge");
            hLbl.setLayoutX(8);
            hLbl.setLayoutY(8);
            hLbl.setMouseTransparent(true);
            col.getChildren().add(hLbl);
        }

        var hl = new Region();
        hl.getStyleClass().add("hover");
        hl.setMouseTransparent(true);
        hl.setVisible(false);
        hl.setPrefHeight(PX);
        hl.prefWidthProperty().bind(col.widthProperty());
        col.getChildren().add(hl);

        col.setOnMouseMoved(e -> {
            if (!holiday && admin) {
                hl.setLayoutY(slot(e.getY()) * PX);
                hl.setVisible(true);
            } else {
                hl.setVisible(false);
            }
        });
        col.setOnMouseExited(e -> hl.setVisible(false));
        col.setOnMouseClicked(e -> {
            LocalDateTime start = d.atTime(OPEN).plusMinutes(15L * slot(e.getY()));
            book(start);
        });

        for (var b : bookings) {
            if (!b.start().toLocalDate().equals(d) || !matchesFilter(b)) continue;
            double y = Duration.between(d.atTime(OPEN), b.start()).toMinutes() / 15.0 * PX;
            double h = Math.max(24, Duration.between(b.start(), b.end()).toMinutes() / 15.0 * PX - 2);

            String text = b.start().format(HM) + "-" + b.end().format(HM) + " | " + b.room()
                    + "\n" + b.subject()
                    + "\nGroup: " + b.classGroup() + " · " + b.teacher();

            var l = new Label(text);
            l.getStyleClass().add("booking");
            if (b.user().equals(user)) l.getStyleClass().add("mine");
            l.setAlignment(Pos.TOP_LEFT);
            l.setLayoutX(2);
            l.setLayoutY(y + 1);
            l.setMinHeight(h);
            l.setPrefHeight(h);
            l.setMaxHeight(h);
            l.prefWidthProperty().bind(col.widthProperty().subtract(4));
            l.setOnMouseMoved(e -> { hl.setVisible(false); e.consume(); });
            l.setOnMouseClicked(e -> { showBooking(b); e.consume(); });
            col.getChildren().add(l);
        }
        return col;
    }

    Node monthView() {
        var grid = new GridPane();
        var names = List.of("Mon", "Tue", "Wed", "Thu", "Fri");
        for (int c = 0; c < 5; c++) {
            var cc = new ColumnConstraints();
            cc.setPercentWidth(20);
            grid.getColumnConstraints().add(cc);
            var h = new Label(names.get(c));
            h.getStyleClass().add("day-head");
            h.setMaxWidth(Double.MAX_VALUE);
            h.setAlignment(Pos.CENTER);
            grid.add(h, c, 0);
        }
        var ym = YearMonth.from(anchor);
        int row = 1;
        for (var mon : monthMondays()) {
            for (int c = 0; c < 5; c++) {
                var d = mon.plusDays(c);
                var cell = new VBox(2);
                cell.getStyleClass().add("month-cell");
                cell.setMinHeight(102);
                if (!YearMonth.from(d).equals(ym)) cell.getStyleClass().add("other");
                if (isHoliday(d)) cell.getStyleClass().add("holiday-cell");

                var num = new Label(String.valueOf(d.getDayOfMonth()));
                num.getStyleClass().add("month-num");
                if (d.equals(LocalDate.now())) num.getStyleClass().add("today");
                cell.getChildren().add(num);

                String hName = holidayName(d);
                if (hName != null) {
                    var hl = new Label(hName);
                    hl.getStyleClass().add("holiday-tag");
                    cell.getChildren().add(hl);
                }

                var day = bookings.stream()
                        .filter(b -> b.start().toLocalDate().equals(d) && matchesFilter(b))
                        .sorted(Comparator.comparing(Booking::start)).toList();
                for (int i = 0; i < Math.min(3, day.size()); i++) {
                    var b = day.get(i);
                    var t = new Label(b.start().format(HM) + "-" + b.end().format(HM)
                            + " " + b.subject() + " (" + b.classGroup() + ")");
                    t.getStyleClass().add("small");
                    cell.getChildren().add(t);
                }
                if (day.size() > 3) {
                    var more = new Label("+" + (day.size() - 3) + " more");
                    more.getStyleClass().add("small");
                    cell.getChildren().add(more);
                }
                cell.setOnMouseClicked(e -> { anchor = d; viewGroup.getToggles().get(2).setSelected(true); });
                grid.add(cell, c, row);
            }
            row++;
        }
        return grid;
    }

    // ---------- booking (admin only, select teacher from DB, 1:30/2:15/3:00 lengths) ----------
    void book(LocalDateTime start) {
        if (user == null) {
            status.setText("Log in as admin to create reservations");
            showLogin();
            return;
        }
        if (!admin) {
            status.setText("Only admins can make reservations");
            return;
        }
        if (rooms.isEmpty()) {
            status.setText("No rooms in database; open Configure first");
            return;
        }
        if (teachers.isEmpty()) {
            status.setText("No teachers in database; open Configure first");
            return;
        }
        if (isHoliday(start.toLocalDate())) {
            status.setText("Cannot book on a Polish holiday (" + holidayName(start.toLocalDate()) + ")");
            return;
        }
        if (!start.isAfter(LocalDateTime.now())) {
            status.setText("That time is in the past");
            return;
        }
        bookingForm(start, null);
    }

    /** New reservation when existing == null, otherwise edit of that single reservation. */
    void bookingForm(LocalDateTime start, Booking existing) {
        var dlg = new Dialog<ButtonType>();
        dlg.setTitle(existing == null ? "New reservation" : "Edit reservation");
        dlg.setHeaderText(existing == null ? "Start: " + start.format(SLOT) : "Change date, time or details");

        var roomChoice = new ComboBox<Room>();
        roomChoice.getItems().setAll(rooms);
        roomChoice.setValue(rooms.get(0));

        var datePick = new DatePicker(start.toLocalDate());
        var timeChoice = timeBox(start.toLocalTime());

        var durationChoice = new ComboBox<Integer>();
        durationChoice.getItems().setAll(Arrays.stream(BLOCKS).boxed().toList());
        if (existing == null) { // offer only lengths that end before closing time
            durationChoice.getItems().removeIf(m -> start.toLocalTime().plusMinutes(m).isAfter(CLOSE));
            if (durationChoice.getItems().isEmpty()) {
                status.setText("Not enough time before 21:15 for a 1:30 lesson");
                return;
            }
        }
        LocalDateTime shownStart = existing == null ? start : null;
        durationChoice.setCellFactory(lv -> durationCell(shownStart));
        durationChoice.setButtonCell(durationCell(shownStart));
        durationChoice.setValue(durationChoice.getItems().get(0));

        var subjectField = new TextField();
        subjectField.setPromptText("Subject name (e.g. Algorithms)");

        var classChoice = new ComboBox<String>();
        classChoice.setEditable(true);
        for (var cg : classGroups) classChoice.getItems().add(cg.name());
        if (!classGroups.isEmpty()) classChoice.setValue(classGroups.get(0).name());
        classChoice.setPromptText("Select or enter class / group");

        var teacherChoice = new ComboBox<Teacher>();
        teacherChoice.getItems().setAll(teachers);
        teacherChoice.setValue(teachers.get(0));

        var repeatChoice = new ComboBox<String>();
        repeatChoice.getItems().setAll("No repetition", "Every week", "Every 2 weeks (e.g. every 2nd Monday)");
        repeatChoice.setValue("No repetition");

        var countSpinner = new Spinner<Integer>(1, 20, 6);
        countSpinner.setEditable(true);
        countSpinner.setDisable(true);
        repeatChoice.setOnAction(e -> countSpinner.setDisable("No repetition".equals(repeatChoice.getValue())));

        if (existing != null) {
            rooms.stream().filter(r -> r.name().equals(existing.room())).findFirst().ifPresent(roomChoice::setValue);
            teachers.stream().filter(t -> t.fullName().equals(existing.teacher())).findFirst()
                    .ifPresent(teacherChoice::setValue);
            durationChoice.setValue((int) Duration.between(existing.start(), existing.end()).toMinutes());
            subjectField.setText(existing.subject());
            classChoice.setValue(existing.classGroup());
        }

        var form = new GridPane();
        form.setHgap(10);
        form.setVgap(8);
        form.setPadding(new Insets(12));
        form.addRow(0, new Label("Room:"), roomChoice);
        int row = 1;
        if (existing != null) {
            form.addRow(row++, new Label("Date:"), datePick);
            form.addRow(row++, new Label("Start:"), timeChoice);
        }
        form.addRow(row++, new Label("Lesson length:"), durationChoice);
        form.addRow(row++, new Label("Subject:"), subjectField);
        form.addRow(row++, new Label("Class / Group:"), classChoice);
        form.addRow(row++, new Label("Teacher:"), teacherChoice);
        if (existing == null) {
            form.addRow(row++, new Label("Repetition:"), repeatChoice);
            form.addRow(row, new Label("Occurrences:"), countSpinner);
        }

        dlg.getDialogPane().setContent(form);
        dlg.getDialogPane().getButtonTypes().addAll(ButtonType.OK, ButtonType.CANCEL);
        themed(dlg);

        dlg.showAndWait().filter(b -> b == ButtonType.OK).ifPresent(b -> {
            Room r = roomChoice.getValue();
            Integer mins = durationChoice.getValue();
            Teacher teacher = teacherChoice.getValue();
            String cls = classChoice.getEditor().getText() != null && !classChoice.getEditor().getText().isBlank()
                    ? classChoice.getEditor().getText().trim()
                    : (classChoice.getValue() == null ? "" : classChoice.getValue().trim());
            if (r == null || mins == null || teacher == null) return;

            if (existing != null) {
                if (datePick.getValue() == null) return;
                send("EDIT\t" + existing.id() + "\t" + r.id() + "\t"
                        + datePick.getValue().atTime(timeChoice.getValue()) + "\t" + mins + "\t"
                        + subjectField.getText().trim() + "\t" + cls + "\t" + teacher.id());
                return;
            }

            String mode = switch (repeatChoice.getValue()) {
                case "Every week" -> "WEEKLY";
                case "Every 2 weeks (e.g. every 2nd Monday)" -> "BIWEEKLY";
                default -> "NONE";
            };
            int count = "NONE".equals(mode) ? 1 : countSpinner.getValue();

            send("BOOK\t" + r.id() + "\t" + start + "\t" + mins + "\t"
                    + subjectField.getText().trim() + "\t"
                    + cls + "\t"
                    + teacher.id() + "\t"
                    + mode + "\t" + count);
        });
    }

    static ComboBox<LocalTime> timeBox(LocalTime value) {
        var box = new ComboBox<LocalTime>();
        for (var t = OPEN; !t.plusMinutes(BLOCKS[0]).isAfter(CLOSE); t = t.plusMinutes(15)) box.getItems().add(t);
        box.setValue(value);
        return box;
    }

    static ListCell<Integer> durationCell(LocalDateTime start) {
        return new ListCell<>() {
            @Override protected void updateItem(Integer m, boolean empty) {
                super.updateItem(m, empty);
                setText(empty || m == null ? ""
                        : fmt(m) + (start == null ? "" : " (until " + start.plusMinutes(m).format(HM) + ")"));
            }
        };
    }

    static String fmt(int minutes) {
        return minutes / 60 + ":" + String.format("%02d", minutes % 60);
    }

    void showBooking(Booking b) {
        var del = new ButtonType("Cancel booking", ButtonBar.ButtonData.OTHER);
        String details = "Subject: " + b.subject()
                + "\nGroup: " + b.classGroup()
                + "\nTeacher: " + b.teacher()
                + "\nRoom: " + b.room()
                + "\nTime: " + b.start().format(SLOT) + " - " + b.end().format(HM)
                + "\nCreated by: " + b.user();
        var a = new Alert(Alert.AlertType.NONE, details, ButtonType.CLOSE);
        a.setTitle("Reservation details");
        var edit = new ButtonType("Edit", ButtonBar.ButtonData.OTHER);
        var delSeries = new ButtonType("Cancel series", ButtonBar.ButtonData.OTHER);
        if (admin) {
            a.getButtonTypes().add(0, del);
            if (b.series()) a.getButtonTypes().add(1, delSeries);
            a.getButtonTypes().add(0, edit);
        }
        themed(a);
        a.showAndWait().ifPresent(r -> {
            if (r == del) send("CANCEL\t" + b.id());
            else if (r == delSeries) send("CANCELSERIES\t" + b.id());
            else if (r == edit) bookingForm(b.start(), b);
        });
    }

    // ---------- dialogs ----------
    void themed(Dialog<?> d) {
        d.initOwner(stage);
        d.getDialogPane().getStylesheets().setAll(root.getScene().getStylesheets());
    }

    void showLogin() {
        var dlg = new Dialog<Void>();
        dlg.setTitle("Log in");
        var name = new TextField();
        name.setPromptText("username");
        var pass = new PasswordField();
        pass.setPromptText("password");
        var accountType = new ComboBox<String>();
        accountType.getItems().setAll("Student", "Teacher");
        accountType.setValue("Student");
        var accountTypeRow = new HBox(8, new Label("Register new account as:"), accountType);
        var msg = new Label();
        msg.setWrapText(true);
        msg.setMaxWidth(440);
        var login = new Button("Log in");
        var register = new Button("Register");
        login.setDefaultButton(true);
        login.setOnAction(e -> send("LOGIN\t" + name.getText() + "\t" + pass.getText()));
        register.setOnAction(e -> send("REGISTER\t" + name.getText() + "\t" + pass.getText() + "\t"
                + accountType.getValue().toLowerCase(Locale.ROOT)));
        var box = new VBox(8, name, pass, accountTypeRow, new HBox(8, login, register), msg);
        box.setPadding(new Insets(10));
        dlg.getDialogPane().setContent(box);
        dlg.getDialogPane().setPrefWidth(480);
        dlg.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
        themed(dlg);
        loginDlg = dlg;
        loginMsg = msg;
        dlg.showAndWait();
        loginDlg = null;
    }

    void showFreeRooms() {
        var dlg = new Dialog<Void>();
        dlg.setTitle("Free rooms");
        var date = new DatePicker(anchor);
        var time = timeBox(LocalTime.of(8, 0));
        var length = new ComboBox<Integer>();
        length.getItems().setAll(Arrays.stream(BLOCKS).boxed().toList());
        length.setCellFactory(lv -> durationCell(null));
        length.setButtonCell(durationCell(null));
        length.setValue(BLOCKS[0]);
        var seats = new Spinner<Integer>(1, 1000, 20);
        seats.setEditable(true);
        var list = new ListView<Room>();
        list.setPlaceholder(new Label("No results"));
        list.setPrefHeight(220);
        var search = new Button("Search");
        search.setOnAction(e -> {
            if (date.getValue() == null) return;
            list.getItems().clear();
            list.setPlaceholder(new Label("No free rooms"));
            send("FREE\t" + date.getValue().atTime(time.getValue()) + "\t" + length.getValue() + "\t" + seats.getValue());
        });
        var box = new VBox(8, new Label("Date:"), date, new Label("Start:"), time, new Label("Length:"), length,
                new Label("Seats needed:"), seats, search, list);
        box.setPadding(new Insets(12));
        dlg.getDialogPane().setContent(box);
        dlg.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
        themed(dlg);
        freeList = list;
        dlg.showAndWait();
        freeList = null;
    }

    void showConfigure() {
        var dlg = new Dialog<Void>();
        dlg.setTitle("Configure");

        var tabs = new TabPane();
        tabs.setTabClosingPolicy(TabPane.TabClosingPolicy.UNAVAILABLE);

        // Tab 1: Room
        var roomName = new TextField();
        roomName.setPromptText("Room name (e.g. A103)");
        var roomSeats = new TextField();
        roomSeats.setPromptText("Seats (e.g. 40)");
        var addRoomBtn = new Button("Add room");
        addRoomBtn.setOnAction(e -> {
            send("ADDROOM\t" + roomName.getText().trim() + "\t" + roomSeats.getText().trim());
            roomName.clear();
            roomSeats.clear();
        });
        var roomBox = new VBox(8, new Label("Room name:"), roomName, new Label("Seats:"), roomSeats, addRoomBtn);
        roomBox.setPadding(new Insets(12));
        tabs.getTabs().add(new Tab("Room", roomBox));

        // Tab 2: Class / Group
        var className = new TextField();
        className.setPromptText("Class / group name (e.g. INF-3B)");
        var classSize = new TextField();
        classSize.setPromptText("Number of students (0 = unknown)");
        var addClassBtn = new Button("Add class");
        var sizeBtn = new Button("Set size of existing");
        java.util.function.Consumer<String> sendClass = cmd -> {
            String size = classSize.getText().isBlank() ? "0" : classSize.getText().trim();
            send(cmd + "\t" + className.getText().trim() + "\t" + size);
            className.clear();
            classSize.clear();
        };
        addClassBtn.setOnAction(e -> sendClass.accept("ADDCLASS"));
        sizeBtn.setOnAction(e -> sendClass.accept("SETCLASSSIZE"));
        var classBox = new VBox(8, new Label("Class / group name:"), className, new Label("Size:"), classSize,
                new HBox(8, addClassBtn, sizeBtn));
        classBox.setPadding(new Insets(12));
        tabs.getTabs().add(new Tab("Class", classBox));

        // Tab 3: Teacher
        var teacherFirst = new TextField();
        teacherFirst.setPromptText("First name (e.g. Jan)");
        var teacherLast = new TextField();
        teacherLast.setPromptText("Surname (e.g. Kowalski)");
        var addTeacherBtn = new Button("Add teacher");
        addTeacherBtn.setOnAction(e -> {
            String full = (teacherFirst.getText().trim() + " " + teacherLast.getText().trim()).trim();
            send("ADDTEACHER\t" + full);
            teacherFirst.clear();
            teacherLast.clear();
        });
        var teacherBox = new VBox(8,
                new Label("First name:"), teacherFirst,
                new Label("Surname:"), teacherLast,
                addTeacherBtn);
        teacherBox.setPadding(new Insets(12));
        tabs.getTabs().add(new Tab("Teacher", teacherBox));

        // Tab 4: User roles
        var userName = new TextField();
        userName.setPromptText("username");
        var role = new ComboBox<String>();
        role.getItems().setAll("student", "teacher", "admin");
        role.setValue("student");
        var roleBtn = new Button("Set role");
        roleBtn.setOnAction(e -> send("SETROLE\t" + userName.getText().trim() + "\t" + role.getValue()));
        var userBox = new VBox(8, new Label("Username:"), userName, new Label("Role:"), role, roleBtn);
        userBox.setPadding(new Insets(12));
        tabs.getTabs().add(new Tab("Users", userBox));

        dlg.getDialogPane().setContent(tabs);
        dlg.getDialogPane().getButtonTypes().add(ButtonType.CLOSE);
        themed(dlg);
        dlg.showAndWait();
    }
}
