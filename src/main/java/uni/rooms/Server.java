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
 *   REGISTER u p | LOGIN u p | LOGOUT |
 *   ROOMS | CLASSES | TEACHERS | LIST fromDate toDate |
 *   BOOK roomId startIso minutes subject classGroup teacherId repeatMode repeatCount |
 *   CANCEL id | ADDROOM name seats | ADDCLASS name | ADDTEACHER fullName
 * Server -> client:
 *   OK msg | ERR msg | LOGGED role username | LOGGEDOUT |
 *   ROOMS item... | CLASSES item... | TEACHERS item... | BOOKINGS item... | CHANGED
 */
public class Server {
    static final int PORT = 5555;
    static final String DB_URL = System.getenv().getOrDefault("DB_URL", "jdbc:mysql://localhost:3306/uni_rooms");
    static final String DB_USER = System.getenv().getOrDefault("DB_USER", "root");
    static final String DB_PASS = System.getenv().getOrDefault("DB_PASS", "");

    static final Set<Integer> BLOCKS = Set.of(90, 135, 180); // 1:30h, 2:15h, 3:00h
    static final LocalTime OPEN = LocalTime.of(7, 30), CLOSE = LocalTime.of(21, 15);
    static final int MAX_REPEAT = 20;

    static final Object BOOK_LOCK = new Object();
    static final List<Client> clients = new CopyOnWriteArrayList<>();

    public static void main(String[] args) throws Exception {
        ensureAdmin();
        ExecutorService pool = Executors.newCachedThreadPool();
        try (ServerSocket ss = new ServerSocket(PORT)) {
            System.out.println("Listening on port " + PORT);
            while (true) pool.execute(new Client(ss.accept()));
        }
    }

    static Connection db() throws SQLException {
        return DriverManager.getConnection(DB_URL, DB_USER, DB_PASS);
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
        int userId;
        boolean admin;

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
                case "REGISTER" -> register(f[1], f[2]);
                case "LOGIN" -> login(f[1], f[2]);
                case "LOGOUT" -> {
                    userId = 0;
                    admin = false;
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
                case "ADDCLASS" -> { if (loggedIn()) addClass(f[1]); }
                case "ADDTEACHER" -> { if (loggedIn()) addTeacher(f[1]); }
                default -> send("ERR", "Unknown command");
            }
        }

        boolean loggedIn() {
            if (userId == 0) send("ERR", "Log in first");
            return userId != 0;
        }

        void register(String u, String p) throws SQLException, GeneralSecurityException {
            if (!u.matches("[A-Za-z0-9_.]{3,30}") || p.length() < 6 || p.length() > 100) {
                send("ERR", "Username: 3-30 letters/digits/_/.  Password: 6-100 characters");
                return;
            }
            try (var c = db(); var ps = c.prepareStatement("INSERT INTO users(username,pass_hash,role) VALUES(?,?,'user')")) {
                ps.setString(1, u);
                ps.setString(2, hash(p));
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
                admin = rs.getString(3).equals("admin");
            }
            send("LOGGED", admin ? "admin" : "user", u);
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
            String sql = "SELECT b.id, r.name, u.username, s.name, cg.name, t.full_name, b.start_ts, b.end_ts "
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
                            + rs.getObject(7, LocalDateTime.class) + "|" + rs.getObject(8, LocalDateTime.class));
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
            int classGroupId = 0;
            int subjectId = 0;
            synchronized (BOOK_LOCK) {
                try (var c = db()) {
                    c.setAutoCommit(false);
                    try {
                        for (var pair : slots) {
                            LocalDateTime s = pair[0];
                            LocalDateTime e = pair[1];
                            try (var ps = c.prepareStatement(
                                    "SELECT 1 FROM bookings WHERE room_id=? AND start_ts<? AND end_ts>?")) {
                                ps.setInt(1, roomId);
                                ps.setObject(2, e);
                                ps.setObject(3, s);
                                if (ps.executeQuery().next()) {
                                    if (occurrences == 1) {
                                        c.rollback();
                                        send("ERR", "That room is already booked at that time");
                                        return;
                                    }
                                    skipped.add(s.toLocalDate() + " (conflict)");
                                    continue;
                                }
                            }
                            if (classGroupId == 0) {
                                classGroupId = ensureNamedValue(c, "class_groups", classGroup);
                                subjectId = ensureNamedValue(c, "subjects", subject);
                            }
                            try (var ps = c.prepareStatement(
                                    "INSERT INTO bookings(room_id,user_id,teacher_id,class_group_id,subject_id,start_ts,end_ts) "
                                            + "VALUES(?,?,?,?,?,?,?)")) {
                                ps.setInt(1, roomId);
                                ps.setInt(2, userId);
                                ps.setInt(3, teacherId);
                                ps.setInt(4, classGroupId);
                                ps.setInt(5, subjectId);
                                ps.setObject(6, s);
                                ps.setObject(7, e);
                                ps.executeUpdate();
                            } catch (SQLIntegrityConstraintViolationException ex) {
                                c.rollback();
                                send("ERR", "Invalid room, teacher, class/group, or subject selected");
                                return;
                            }
                            created++;
                        }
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
            try (var c = db(); var ps = c.prepareStatement("DELETE FROM bookings WHERE id=?")) {
                ps.setInt(1, id);
                if (ps.executeUpdate() == 0) {
                    send("ERR", "Reservation no longer exists");
                    return;
                }
            }
            send("OK", "Cancelled");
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

        void addClass(String name) throws SQLException {
            if (!admin) { send("ERR", "Admins only"); return; }
            String clean = sanitizeField(name, 60);
            if (clean == null) {
                send("ERR", "Class/group name must be 1-60 characters");
                return;
            }
            try (var c = db(); var ps = c.prepareStatement("INSERT INTO class_groups(name) VALUES(?)")) {
                ps.setString(1, clean);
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