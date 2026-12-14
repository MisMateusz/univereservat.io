package uni.rooms;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.*;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Line protocol over TCP: fields are TAB-separated, list items inside a field are '|'-separated.
 * Client -> server:
 *   REGISTER u p [student|teacher] | LOGIN u p | LOGOUT |
 *   ROOMS | CLASSES | TEACHERS | LIST fromDate toDate |
 *   BOOK roomId startIso minutes subject classGroup teacherId repeatMode repeatCount |
 *   CANCEL id | CANCELSERIES id | EDIT id roomId startIso minutes subject classGroup teacherId |
 *   FREE startIso minutes seats | SETROLE username role |
 *   ADDROOM name seats | ADDCLASS name size | SETCLASSSIZE name size | ADDTEACHER fullName
 * Server -> client:
 *   OK msg | ERR msg | LOGGED role username | LOGGEDOUT |
 *   ROOMS item... | CLASSES item... | TEACHERS item... | BOOKINGS item... |
 *   FREEROOMS item... | CHANGED
 */
public class Server {
    static final int PORT = Integer.parseInt(System.getenv().getOrDefault("PORT", "5555"));
    static final int HTTP_PORT = Integer.parseInt(System.getenv().getOrDefault("HTTP_PORT", "8081"));
    static final String DB_URL = System.getenv().getOrDefault("DB_URL", "jdbc:mysql://localhost:3306/uni_rooms");
    static final String DB_USER = System.getenv().getOrDefault("DB_USER", "root");
    static final String DB_PASS = System.getenv().getOrDefault("DB_PASS", "");

    static final Set<Integer> BLOCKS = Set.of(90, 135, 180); // 1:30h, 2:15h, 3:00h
    static final LocalTime OPEN = LocalTime.of(7, 30), CLOSE = LocalTime.of(21, 15);
    static final int MAX_REPEAT = 20;

    static final Object BOOK_LOCK = new Object();
    static final List<Client> clients = new CopyOnWriteArrayList<>();

    public static void main(String[] args) throws Exception {
        ensureSchemaCompatibility();
        ensureAdmin();
        OutboxPublisher.startIfConfigured();
        TimetableHttpApi.start(HTTP_PORT);
        ExecutorService pool = Executors.newCachedThreadPool();
        try (ServerSocket ss = new ServerSocket(PORT)) {
            System.out.println("Timetable TCP service listening on port " + PORT);
            while (true) pool.execute(new Client(ss.accept()));
        }
    }

    static Connection db() throws SQLException {
        return DriverManager.getConnection(DB_URL, DB_USER, DB_PASS);
    }

    static void ensureSchemaCompatibility() throws SQLException {
        try (var c = db(); var st = c.createStatement()) {
            if (!columnExists(c, "class_groups", "size")) {
                st.executeUpdate("ALTER TABLE class_groups ADD COLUMN size INT UNSIGNED NOT NULL DEFAULT 0");
            }
            if (!columnExists(c, "bookings", "series_id")) {
                st.executeUpdate("ALTER TABLE bookings ADD COLUMN series_id CHAR(36) NULL");
            }
            ensureUserRoles(c, st);
            st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS event_outbox (
                      id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
                      event_id CHAR(36) NOT NULL UNIQUE,
                      aggregate_key VARCHAR(100) NOT NULL,
                      event_type VARCHAR(100) NOT NULL,
                      payload JSON NOT NULL,
                      created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      published_at TIMESTAMP NULL,
                      KEY ix_event_outbox_pending (published_at, id)
                    ) ENGINE=InnoDB
                    """);
        }
    }

    private static void ensureUserRoles(Connection c, Statement st) throws SQLException {
        String roleType;
        try (var ps = c.prepareStatement("""
                SELECT column_type FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name='users' AND column_name='role'
                """);
             var rs = ps.executeQuery()) {
            if (!rs.next()) return;
            roleType = rs.getString(1).toLowerCase(Locale.ROOT);
        }

        if (needsUserRoleMigration(roleType)) {
            st.executeUpdate("ALTER TABLE users MODIFY role ENUM('user','student','teacher','admin') NOT NULL DEFAULT 'student'");
            st.executeUpdate("UPDATE users SET role='student' WHERE role='user'");
            st.executeUpdate("ALTER TABLE users MODIFY role ENUM('student','teacher','admin') NOT NULL DEFAULT 'student'");
        }
    }

    static boolean needsUserRoleMigration(String roleType) {
        String normalized = roleType.toLowerCase(Locale.ROOT);
        return !normalized.contains("'student'")
                || !normalized.contains("'teacher'")
                || normalized.contains("'user'");
    }

    static boolean isRegistrableRole(String role) {
        return "student".equals(role) || "teacher".equals(role);
    }

    private static boolean columnExists(Connection c, String table, String column) throws SQLException {
        try (var ps = c.prepareStatement("""
                SELECT 1 FROM information_schema.columns
                WHERE table_schema=DATABASE() AND table_name=? AND column_name=?
                """)) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (var rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    static void enqueueBookingEvent(Connection c, String eventType, int bookingId, int userId) throws SQLException {
        String eventId = UUID.randomUUID().toString();
        String payload = "{\"eventId\":\"" + eventId + "\",\"eventType\":\"" + eventType
                + "\",\"eventVersion\":1,\"occurredAt\":\"" + Instant.now()
                + "\",\"bookingId\":" + bookingId + ",\"userId\":" + userId + "}";
        try (var ps = c.prepareStatement("""
                INSERT INTO event_outbox(event_id, aggregate_key, event_type, payload)
                VALUES(?,?,?,?)
                """)) {
            ps.setString(1, eventId);
            ps.setString(2, Integer.toString(bookingId));
            ps.setString(3, eventType);
            ps.setString(4, payload);
            ps.executeUpdate();
        }
    }

    static void ensureAdmin() throws Exception {
        try (var c = db(); var st = c.createStatement();
             var rs = st.executeQuery("SELECT 1 FROM users WHERE role='admin' LIMIT 1")) {
            if (rs.next()) return;
            String pw = UUID.randomUUID().toString().substring(0, 12);
            try (var ps = c.prepareStatement("INSERT INTO users(username,pass_hash,role) VALUES('admin',?,'admin')")) {
                ps.setString(1, hash(pw));
                ps.executeUpdate();
            }
            System.out.println("Created admin account -> username: admin  password: " + pw);
        }
    }

    static String hash(String pw) throws GeneralSecurityException {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        return hash(pw, salt);
    }

    static String hash(String pw, byte[] salt) throws GeneralSecurityException {
        var key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(new PBEKeySpec(pw.toCharArray(), salt, 120_000, 256));
        var b64 = Base64.getEncoder();
        return b64.encodeToString(salt) + ":" + b64.encodeToString(key.getEncoded());
    }

    static boolean check(String pw, String stored) throws GeneralSecurityException {
        byte[] salt = Base64.getDecoder().decode(stored.split(":")[0]);
        return MessageDigest.isEqual(hash(pw, salt).getBytes(UTF_8), stored.getBytes(UTF_8));
    }

    // Polish statutory days off (fixed + Easter Monday + Corpus Christi)
    static Set<LocalDate> polishHolidays(int year) {
        Set<LocalDate> days = new HashSet<>(Set.of(
                LocalDate.of(year, 1, 1),   // Nowy Rok
                LocalDate.of(year, 1, 6),   // Trzech Króli
                LocalDate.of(year, 5, 1),   // Święto Pracy
                LocalDate.of(year, 5, 3),   // Święto Konstytucji 3 Maja
                LocalDate.of(year, 8, 15),  // Wniebowzięcie NMP
                LocalDate.of(year, 11, 1),  // Wszystkich Świętych
                LocalDate.of(year, 11, 11), // Narodowe Święto Niepodległości
                LocalDate.of(year, 12, 25), // Boże Narodzenie (pierwszy dzień)
                LocalDate.of(year, 12, 26)  // Boże Narodzenie (drugi dzień)
        ));
        LocalDate easterSunday = easterSunday(year);
        days.add(easterSunday.plusDays(1));  // Poniedziałek Wielkanocny
        days.add(easterSunday.plusDays(60)); // Boże Ciało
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

    static boolean isPolishHoliday(LocalDate date) {
        return polishHolidays(date.getYear()).contains(date);
    }

    static String validateSingle(LocalDateTime start, int minutes, LocalDateTime now) {
        if (!BLOCKS.contains(minutes)) return "Length must be 1:30, 2:15 or 3:00";
        if (start.getDayOfWeek().getValue() >= 6) return "Classes can be scheduled Monday to Friday only";
        if (isPolishHoliday(start.toLocalDate())) return "Selected date is a Polish public holiday (day off)";
        if (start.getMinute() % 15 != 0 || start.getSecond() != 0 || start.getNano() != 0)
            return "Start must be on a 15-minute mark";
        LocalDateTime end = start.plusMinutes(minutes);
        if (!end.toLocalDate().equals(start.toLocalDate())
                || start.toLocalTime().isBefore(OPEN)
                || end.toLocalTime().isAfter(CLOSE))
            return "Bookings must fit between 07:30 and 21:15";
        if (!start.isAfter(now)) return "Start time is in the past";
        return null;
    }

    static String sanitizeField(String raw, int maxLen) {
        String clean = raw == null ? "" : raw.replaceAll("[\\t|\\r\\n]", " ").trim();
        if (clean.isEmpty() || clean.length() > maxLen) return null;
        return clean;
    }

    static void broadcast() {
        for (Client c : clients) c.send("CHANGED");
    }

    static class Client implements Runnable {
        final Socket sock;
        PrintWriter out;
        volatile int userId;
        volatile boolean admin;
        volatile String role;

        Client(Socket s) { sock = s; }

        void send(String... fields) { out.println(String.join("\t", fields)); }

        @Override public void run() {
            try (sock; var in = new BufferedReader(new InputStreamReader(sock.getInputStream(), UTF_8))) {
                out = new PrintWriter(new OutputStreamWriter(sock.getOutputStream(), UTF_8), true);
                clients.add(this);
                String line;
                while ((line = in.readLine()) != null) {
                    try {
                        handle(line.split("\t", -1));
                    } catch (SQLException | GeneralSecurityException e) {
                        e.printStackTrace();
                        send("ERR", "Server error");
                    } catch (RuntimeException e) {
                        send("ERR", "Bad request");
                    }
                }
            } catch (IOException ignored) {
            } finally {
                clients.remove(this);
            }
        }

        void handle(String[] f) throws SQLException, GeneralSecurityException {
            switch (f[0]) {
                case "ROOMS" -> rooms();
                case "CLASSES" -> classes();
                case "TEACHERS" -> teachers();
                case "LIST" -> list(LocalDate.parse(f[1]), LocalDate.parse(f[2]));
                case "REGISTER" -> register(f[1], f[2], f.length > 3 ? f[3] : "student");
                case "LOGIN" -> login(f[1], f[2]);
                case "LOGOUT" -> {
                    userId = 0;
                    admin = false;
                    role = null;
                    send("LOGGEDOUT");
                }
                case "BOOK" -> {
                    if (loggedIn()) book(
                            Integer.parseInt(f[1]),
                            LocalDateTime.parse(f[2]),
                            Integer.parseInt(f[3]),
                            f[4],
                            f[5],
                            Integer.parseInt(f[6]),
                            f[7],
                            Integer.parseInt(f[8])
                    );
                }
                case "CANCEL" -> { if (loggedIn()) cancel(Integer.parseInt(f[1])); }
                case "ADDROOM" -> { if (loggedIn()) addRoom(f[1], Integer.parseInt(f[2])); }
                case "ADDCLASS" -> { if (loggedIn()) addClass(f[1], Integer.parseInt(f[2])); }
                case "SETCLASSSIZE" -> { if (loggedIn()) setClassSize(f[1], Integer.parseInt(f[2])); }
                case "CANCELSERIES" -> { if (loggedIn()) cancelSeries(Integer.parseInt(f[1])); }
                case "EDIT" -> {
                    if (loggedIn()) edit(Integer.parseInt(f[1]), Integer.parseInt(f[2]), LocalDateTime.parse(f[3]),
                            Integer.parseInt(f[4]), f[5], f[6], Integer.parseInt(f[7]));
                }
                case "FREE" -> freeRooms(LocalDateTime.parse(f[1]), Integer.parseInt(f[2]), Integer.parseInt(f[3]));
                case "SETROLE" -> { if (loggedIn()) setRole(f[1], f[2]); }
                case "ADDTEACHER" -> { if (loggedIn()) addTeacher(f[1]); }
                default -> send("ERR", "Unknown command");
            }
        }

        boolean loggedIn() {
            if (userId == 0) send("ERR", "Log in first");
            return userId != 0;
        }

        void register(String u, String p, String role) throws SQLException, GeneralSecurityException {
            if (!u.matches("[A-Za-z0-9_.]{3,30}") || p.length() < 6 || p.length() > 100) {
                send("ERR", "Username: 3-30 letters/digits/_/.  Password: 6-100 characters");
                return;
            }
            if (!isRegistrableRole(role)) {
                send("ERR", "Choose student or teacher for the new account");
                return;
            }
            try (var c = db(); var ps = c.prepareStatement("INSERT INTO users(username,pass_hash,role) VALUES(?,?,?)")) {
                ps.setString(1, u);
                ps.setString(2, hash(p));
                ps.setString(3, role);
                ps.executeUpdate();
                send("OK", "Registered, you can log in now");
            } catch (SQLIntegrityConstraintViolationException e) {
                send("ERR", "Username already taken");
            }
        }

        void login(String u, String p) throws SQLException, GeneralSecurityException {
            try (var c = db(); var ps = c.prepareStatement("SELECT id,pass_hash,role FROM users WHERE username=?")) {
                ps.setString(1, u);
                var rs = ps.executeQuery();
                if (!rs.next() || !check(p, rs.getString(2))) {
                    send("ERR", "Wrong username or password");
                    return;
                }
                userId = rs.getInt(1);
                role = rs.getString(3);
                admin = role.equals("admin");
            }
            send("LOGGED", role, u);
        }

        void rooms() throws SQLException {
            try (var c = db(); var rs = c.prepareStatement("SELECT id,name,capacity FROM rooms ORDER BY name").executeQuery()) {
                List<String> r = new ArrayList<>(List.of("ROOMS"));
                while (rs.next()) r.add(rs.getInt(1) + "|" + rs.getString(2) + "|" + rs.getInt(3));
                send(r.toArray(new String[0]));
            }
        }

        void classes() throws SQLException {
            try (var c = db(); var rs = c.prepareStatement("SELECT id,name FROM class_groups ORDER BY name").executeQuery()) {
                List<String> r = new ArrayList<>(List.of("CLASSES"));
                while (rs.next()) r.add(rs.getInt(1) + "|" + rs.getString(2));
                send(r.toArray(new String[0]));
            }
        }

        void teachers() throws SQLException {
            try (var c = db(); var rs = c.prepareStatement("SELECT id,full_name FROM teachers ORDER BY full_name").executeQuery()) {
                List<String> r = new ArrayList<>(List.of("TEACHERS"));
                while (rs.next()) r.add(rs.getInt(1) + "|" + rs.getString(2));
                send(r.toArray(new String[0]));
            }
        }

        void list(LocalDate from, LocalDate to) throws SQLException {
            if (to.isBefore(from) || from.plusDays(180).isBefore(to)) throw new IllegalArgumentException();
            String sql = "SELECT b.id, r.name, u.username, s.name, cg.name, t.full_name, b.start_ts, b.end_ts, b.series_id "
                    + "FROM bookings b "
                    + "JOIN rooms r ON r.id=b.room_id "
                    + "JOIN users u ON u.id=b.user_id "
                    + "JOIN teachers t ON t.id=b.teacher_id "
                    + "JOIN subjects s ON s.id=b.subject_id "
                    + "JOIN class_groups cg ON cg.id=b.class_group_id "
                    + "WHERE b.start_ts>=? AND b.start_ts<? ORDER BY b.start_ts, r.name";
            try (var c = db(); var ps = c.prepareStatement(sql)) {
                ps.setObject(1, from.atStartOfDay());
                ps.setObject(2, to.plusDays(1).atStartOfDay());
                var rs = ps.executeQuery();
                List<String> r = new ArrayList<>(List.of("BOOKINGS"));
                while (rs.next()) {
                    r.add(rs.getInt(1) + "|" + rs.getString(2) + "|" + rs.getString(3) + "|"
                            + rs.getString(4) + "|" + rs.getString(5) + "|" + rs.getString(6) + "|"
                            + rs.getObject(7, LocalDateTime.class) + "|" + rs.getObject(8, LocalDateTime.class) + "|"
                            + (rs.getString(9) == null ? "0" : "1"));
                }
                send(r.toArray(new String[0]));
            }
        }

        int ensureNamedValue(Connection c, String table, String name) throws SQLException {
            String sql = "INSERT INTO " + table + " (name) VALUES (?) "
                    + "ON DUPLICATE KEY UPDATE id=LAST_INSERT_ID(id)";
            try (var ps = c.prepareStatement(sql)) {
                ps.setString(1, name);
                ps.executeUpdate();
            }
            try (var ps = c.prepareStatement("SELECT id FROM " + table + " WHERE name=?")) {
                ps.setString(1, name);
                try (var rs = ps.executeQuery()) {
                    if (rs.next()) return rs.getInt(1);
                }
            }
            throw new SQLException("Could not resolve " + table + " value");
        }

        /** Returns why the slot cannot be used, or null. ignoreId is the booking being edited (0 = none). */
        String conflict(Connection c, int ignoreId, int roomId, int teacherId, int groupId,
                        LocalDateTime start, LocalDateTime end) throws SQLException {
            String sql = "SELECT room_id, teacher_id FROM bookings WHERE start_ts<? AND end_ts>? AND id<>? "
                    + "AND (room_id=? OR teacher_id=? OR class_group_id=?)";
            try (var ps = c.prepareStatement(sql)) {
                ps.setObject(1, end);
                ps.setObject(2, start);
                ps.setInt(3, ignoreId);
                ps.setInt(4, roomId);
                ps.setInt(5, teacherId);
                ps.setInt(6, groupId);
                try (var rs = ps.executeQuery()) {
                    boolean room = false, teacher = false, any = false;
                    while (rs.next()) {
                        any = true;
                        room |= rs.getInt(1) == roomId;
                        teacher |= rs.getInt(2) == teacherId;
                    }
                    if (!any) return null;
                    if (room) return "That room is already booked at that time";
                    if (teacher) return "The teacher already has a class at that time";
                    return "The class/group already has a class at that time";
                }
            }
        }

        String capacityProblem(Connection c, int roomId, int groupId) throws SQLException {
            String sql = "SELECT r.capacity, g.size FROM rooms r, class_groups g WHERE r.id=? AND g.id=?";
            try (var ps = c.prepareStatement(sql)) {
                ps.setInt(1, roomId);
                ps.setInt(2, groupId);
                try (var rs = ps.executeQuery()) {
                    if (!rs.next()) return "Invalid room or class/group";
                    if (rs.getInt(2) > rs.getInt(1))
                        return "Room too small: " + rs.getInt(1) + " seats for a group of " + rs.getInt(2);
                    return null;
                }
            }
        }

        void book(int roomId, LocalDateTime start, int minutes, String subjectRaw, String groupRaw,
                  int teacherId, String repeatMode, int repeatCount) throws SQLException {
            if (!admin) {
                send("ERR", "Only admins can make reservations");
                return;
            }
            String subject = sanitizeField(subjectRaw, 100);
            String classGroup = sanitizeField(groupRaw, 60);
            if (subject == null || classGroup == null || teacherId <= 0) {
                send("ERR", "Subject, class/group, and teacher from database are required");
                return;
            }

            int occurrences;
            int weekStep;
            switch (repeatMode) {
                case "NONE" -> { occurrences = 1; weekStep = 1; }
                case "WEEKLY" -> {
                    occurrences = Math.max(1, Math.min(MAX_REPEAT, repeatCount));
                    weekStep = 1;
                }
                case "BIWEEKLY" -> {
                    occurrences = Math.max(1, Math.min(MAX_REPEAT, repeatCount));
                    weekStep = 2;
                }
                default -> {
                    send("ERR", "Invalid repetition mode");
                    return;
                }
            }

            LocalDateTime now = LocalDateTime.now();
            List<LocalDateTime[]> slots = new ArrayList<>();
            List<String> skipped = new ArrayList<>();

            for (int idx = 0; idx < occurrences; idx++) {
                LocalDateTime occStart = start.plusWeeks((long) idx * weekStep);
                LocalDateTime occEnd = occStart.plusMinutes(minutes);
                String err = validateSingle(occStart, minutes, now);
                if (err != null) {
                    if (occurrences == 1) {
                        send("ERR", err);
                        return;
                    }
                    skipped.add(occStart.toLocalDate() + " (" + err + ")");
                    continue;
                }
                slots.add(new LocalDateTime[] { occStart, occEnd });
            }

            if (slots.isEmpty()) {
                send("ERR", "No valid dates to book (check holidays, weekends, or past dates)");
                return;
            }

            int created = 0;
            String seriesId = occurrences > 1 ? UUID.randomUUID().toString() : null;
            synchronized (BOOK_LOCK) {
                try (var c = db()) {
                    c.setAutoCommit(false);
                    try {
                        int classGroupId = ensureNamedValue(c, "class_groups", classGroup);
                        int subjectId = ensureNamedValue(c, "subjects", subject);
                        String tooSmall = capacityProblem(c, roomId, classGroupId);
                        if (tooSmall != null) {
                            c.rollback();
                            send("ERR", tooSmall);
                            return;
                        }
                        for (var pair : slots) {
                            LocalDateTime s = pair[0];
                            LocalDateTime e = pair[1];
                            String clash = conflict(c, 0, roomId, teacherId, classGroupId, s, e);
                            if (clash != null) {
                                if (occurrences == 1) {
                                    c.rollback();
                                    send("ERR", clash);
                                    return;
                                }
                                skipped.add(s.toLocalDate() + " (" + clash + ")");
                                continue;
                            }
                            try (var ps = c.prepareStatement(
                                    "INSERT INTO bookings(room_id,user_id,teacher_id,class_group_id,subject_id,start_ts,end_ts,series_id) "
                                            + "VALUES(?,?,?,?,?,?,?,?)", Statement.RETURN_GENERATED_KEYS)) {
                                ps.setInt(1, roomId);
                                ps.setInt(2, userId);
                                ps.setInt(3, teacherId);
                                ps.setInt(4, classGroupId);
                                ps.setInt(5, subjectId);
                                ps.setObject(6, s);
                                ps.setObject(7, e);
                                ps.setString(8, seriesId);
                                ps.executeUpdate();
                                try (var keys = ps.getGeneratedKeys()) {
                                    if (!keys.next()) throw new SQLException("Booking insert returned no ID");
                                    enqueueBookingEvent(c, "BookingCreated", keys.getInt(1), userId);
                                }
                            } catch (SQLIntegrityConstraintViolationException ex) {
                                c.rollback();
                                send("ERR", "Invalid room, teacher, class/group, or subject selected");
                                return;
                            }
                            created++;
                        }
                        if (created == 0) c.rollback(); // do not keep new group/subject names
                        c.commit();
                    } catch (SQLException ex) {
                        c.rollback();
                        throw ex;
                    } finally {
                        c.setAutoCommit(true);
                    }
                }
            }

            if (created == 0) {
                send("ERR", "Could not book any occurrence: " + String.join(", ", skipped));
                return;
            }

            String msg = "Booked " + created + (created == 1 ? " reservation" : " reservations");
            if (!skipped.isEmpty()) msg += " (skipped: " + String.join(", ", skipped) + ")";
            send("OK", msg);
            broadcast();
        }

        void cancel(int id) throws SQLException {
            if (!admin) {
                send("ERR", "Only admins can cancel reservations");
                return;
            }
            try (var c = db()) {
                c.setAutoCommit(false);
                try {
                    int ownerId;
                    try (var ps = c.prepareStatement("SELECT user_id FROM bookings WHERE id=?")) {
                        ps.setInt(1, id);
                        try (var rs = ps.executeQuery()) {
                            if (!rs.next()) {
                                c.rollback();
                                send("ERR", "Reservation no longer exists");
                                return;
                            }
                            ownerId = rs.getInt(1);
                        }
                    }
                    try (var ps = c.prepareStatement("DELETE FROM bookings WHERE id=?")) {
                        ps.setInt(1, id);
                        ps.executeUpdate();
                    }
                    enqueueBookingEvent(c, "BookingCancelled", id, ownerId);
                    c.commit();
                } catch (SQLException ex) {
                    c.rollback();
                    throw ex;
                } finally {
                    c.setAutoCommit(true);
                }
            }
            send("OK", "Cancelled");
            broadcast();
        }

        void edit(int id, int roomId, LocalDateTime start, int minutes, String subjectRaw, String groupRaw,
                  int teacherId) throws SQLException {
            if (!admin) { send("ERR", "Only admins can edit reservations"); return; }
            String subject = sanitizeField(subjectRaw, 100);
            String classGroup = sanitizeField(groupRaw, 60);
            if (subject == null || classGroup == null || teacherId <= 0) {
                send("ERR", "Subject, class/group, and teacher from database are required");
                return;
            }
            String err = validateSingle(start, minutes, LocalDateTime.now());
            if (err != null) { send("ERR", err); return; }
            LocalDateTime end = start.plusMinutes(minutes);
            synchronized (BOOK_LOCK) {
                try (var c = db()) {
                    c.setAutoCommit(false);
                    try {
                        int groupId = ensureNamedValue(c, "class_groups", classGroup);
                        int subjectId = ensureNamedValue(c, "subjects", subject);
                        String problem = capacityProblem(c, roomId, groupId);
                        if (problem == null) problem = conflict(c, id, roomId, teacherId, groupId, start, end);
                        if (problem != null) { c.rollback(); send("ERR", problem); return; }
                        int ownerId;
                        try (var ps = c.prepareStatement("SELECT user_id FROM bookings WHERE id=?")) {
                            ps.setInt(1, id);
                            try (var rs = ps.executeQuery()) {
                                if (!rs.next()) {
                                    c.rollback();
                                    send("ERR", "Reservation no longer exists");
                                    return;
                                }
                                ownerId = rs.getInt(1);
                            }
                        }
                        try (var ps = c.prepareStatement("UPDATE bookings SET room_id=?, teacher_id=?, "
                                + "class_group_id=?, subject_id=?, start_ts=?, end_ts=? WHERE id=?")) {
                            ps.setInt(1, roomId);
                            ps.setInt(2, teacherId);
                            ps.setInt(3, groupId);
                            ps.setInt(4, subjectId);
                            ps.setObject(5, start);
                            ps.setObject(6, end);
                            ps.setInt(7, id);
                            if (ps.executeUpdate() == 0) {
                                c.rollback();
                                send("ERR", "Reservation no longer exists");
                                return;
                            }
                        }
                        enqueueBookingEvent(c, "BookingRescheduled", id, ownerId);
                        c.commit();
                    } catch (SQLIntegrityConstraintViolationException ex) {
                        c.rollback();
                        send("ERR", "Invalid room or teacher selected");
                        return;
                    } catch (SQLException ex) {
                        c.rollback();
                        throw ex;
                    }
                }
            }
            send("OK", "Reservation updated");
            broadcast();
        }

        /** Removes all future occurrences of the series; past ones stay as history. */
        void cancelSeries(int id) throws SQLException {
            if (!admin) { send("ERR", "Only admins can cancel reservations"); return; }
            String series = null;
            int removed = 0;
            try (var c = db()) {
                c.setAutoCommit(false);
                try {
                    try (var ps = c.prepareStatement("SELECT series_id FROM bookings WHERE id=?")) {
                        ps.setInt(1, id);
                        try (var rs = ps.executeQuery()) {
                            if (rs.next()) series = rs.getString(1);
                        }
                    }
                    if (series != null) {
                        List<int[]> future = new ArrayList<>();
                        try (var ps = c.prepareStatement(
                                "SELECT id,user_id FROM bookings WHERE series_id=? AND start_ts>?")) {
                            ps.setString(1, series);
                            ps.setObject(2, LocalDateTime.now());
                            try (var rs = ps.executeQuery()) {
                                while (rs.next()) future.add(new int[] { rs.getInt(1), rs.getInt(2) });
                            }
                        }
                        for (int[] booking : future) {
                            enqueueBookingEvent(c, "BookingCancelled", booking[0], booking[1]);
                        }
                        try (var ps = c.prepareStatement("DELETE FROM bookings WHERE series_id=? AND start_ts>?")) {
                            ps.setString(1, series);
                            ps.setObject(2, LocalDateTime.now());
                            removed = ps.executeUpdate();
                        }
                    }
                    c.commit();
                } catch (SQLException ex) {
                    c.rollback();
                    throw ex;
                } finally {
                    c.setAutoCommit(true);
                }
            }
            if (removed == 0) { send("ERR", "No future reservations in this series"); return; }
            send("OK", "Cancelled " + removed + " reservations");
            broadcast();
        }

        void freeRooms(LocalDateTime start, int minutes, int seats) throws SQLException {
            String err = validateSingle(start, minutes, LocalDateTime.now());
            if (err != null) { send("ERR", err); return; }
            String sql = "SELECT id,name,capacity FROM rooms WHERE capacity>=? AND id NOT IN "
                    + "(SELECT room_id FROM bookings WHERE start_ts<? AND end_ts>?) ORDER BY capacity, name";
            try (var c = db(); var ps = c.prepareStatement(sql)) {
                ps.setInt(1, seats);
                ps.setObject(2, start.plusMinutes(minutes));
                ps.setObject(3, start);
                var rs = ps.executeQuery();
                List<String> r = new ArrayList<>(List.of("FREEROOMS"));
                while (rs.next()) r.add(rs.getInt(1) + "|" + rs.getString(2) + "|" + rs.getInt(3));
                send(r.toArray(new String[0]));
            }
        }

        void setRole(String username, String role) throws SQLException {
            if (!admin) { send("ERR", "Admins only"); return; }
            if (!Set.of("student", "teacher", "admin").contains(role)) { send("ERR", "Unknown role"); return; }
            int target;
            try (var c = db()) {
                try (var ps = c.prepareStatement("SELECT id FROM users WHERE username=?")) {
                    ps.setString(1, username);
                    var rs = ps.executeQuery();
                    if (!rs.next()) { send("ERR", "No such user"); return; }
                    target = rs.getInt(1);
                }
                if (target == userId) { send("ERR", "You cannot change your own role"); return; }
                try (var ps = c.prepareStatement("UPDATE users SET role=? WHERE id=?")) {
                    ps.setString(1, role);
                    ps.setInt(2, target);
                    ps.executeUpdate();
                }
            }
            // apply to sessions that are already logged in
            for (Client other : clients) {
                if (other.userId == target) {
                    other.role = role;
                    other.admin = role.equals("admin");
                    other.send("LOGGED", role, username);
                }
            }
            send("OK", "Role changed");
        }

        void setClassSize(String name, int size) throws SQLException {
            if (!admin) { send("ERR", "Admins only"); return; }
            if (size < 0) { send("ERR", "Size cannot be negative"); return; }
            try (var c = db(); var ps = c.prepareStatement("UPDATE class_groups SET size=? WHERE name=?")) {
                ps.setInt(1, size);
                ps.setString(2, name.trim());
                if (ps.executeUpdate() == 0) { send("ERR", "No such class/group"); return; }
            }
            send("OK", "Group size saved");
            broadcast();
        }

        void addRoom(String name, int seats) throws SQLException {
            if (!admin) { send("ERR", "Admins only"); return; }
            String clean = sanitizeField(name, 50);
            if (clean == null || seats < 1) {
                send("ERR", "Room name 1-50 characters, seats at least 1");
                return;
            }
            try (var c = db(); var ps = c.prepareStatement("INSERT INTO rooms(name,capacity) VALUES(?,?)")) {
                ps.setString(1, clean);
                ps.setInt(2, seats);
                ps.executeUpdate();
            } catch (SQLIntegrityConstraintViolationException e) {
                send("ERR", "Room already exists");
                return;
            }
            send("OK", "Room added");
            broadcast();
        }

        void addClass(String name, int size) throws SQLException {
            if (!admin) { send("ERR", "Admins only"); return; }
            String clean = sanitizeField(name, 60);
            if (clean == null || size < 0) {
                send("ERR", "Class/group name must be 1-60 characters, size 0 or more");
                return;
            }
            try (var c = db(); var ps = c.prepareStatement("INSERT INTO class_groups(name,size) VALUES(?,?)")) {
                ps.setString(1, clean);
                ps.setInt(2, size);
                ps.executeUpdate();
            } catch (SQLIntegrityConstraintViolationException e) {
                send("ERR", "Class/group already exists");
                return;
            }
            send("OK", "Class/group added");
            broadcast();
        }

        void addTeacher(String fullName) throws SQLException {
            if (!admin) { send("ERR", "Admins only"); return; }
            String clean = sanitizeField(fullName, 100);
            if (clean == null || !clean.contains(" ")) {
                send("ERR", "Enter teacher's first name and surname");
                return;
            }
            try (var c = db(); var ps = c.prepareStatement("INSERT INTO teachers(full_name) VALUES(?)")) {
                ps.setString(1, clean);
                ps.executeUpdate();
            } catch (SQLIntegrityConstraintViolationException e) {
                send("ERR", "Teacher already exists");
                return;
            }
            send("OK", "Teacher added");
            broadcast();
        }
    }
}
