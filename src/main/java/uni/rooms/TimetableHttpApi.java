package uni.rooms;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;

final class TimetableHttpApi {
    private TimetableHttpApi() {}

    static HttpServer start(int port) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", TimetableHttpApi::handle);
        server.setExecutor(Executors.newCachedThreadPool(task -> {
            Thread thread = new Thread(task, "timetable-http-request");
            thread.setDaemon(true);
            return thread;
        }));
        server.start();
        System.out.println("Timetable HTTP API listening on port " + port);
        return server;
    }

    private static void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        try {
            if (!"GET".equals(exchange.getRequestMethod())) {
                respond(exchange, 405, "{\"error\":\"Method not allowed\"}");
                return;
            }
            String body = switch (path) {
                case "/health" -> "{\"status\":\"UP\",\"service\":\"timetable\"}";
                case "/api/v1/rooms" -> rooms();
                case "/api/v1/classes" -> classes();
                case "/api/v1/teachers" -> teachers();
                case "/api/v1/bookings" -> bookings(exchange);
                default -> null;
            };
            if (body == null) respond(exchange, 404, "{\"error\":\"Not found\"}");
            else respond(exchange, 200, body);
        } catch (IllegalArgumentException e) {
            respond(exchange, 400, "{\"error\":\"" + escape(e.getMessage()) + "\"}");
        } catch (SQLException e) {
            System.err.println("Timetable HTTP query failed: " + e.getMessage());
            respond(exchange, 500, "{\"error\":\"Service unavailable\"}");
        } finally {
            exchange.close();
        }
    }

    private static String rooms() throws SQLException {
        List<String> values = new ArrayList<>();
        try (var c = Server.db();
             var st = c.prepareStatement("SELECT id,name,capacity FROM rooms ORDER BY name");
             var rs = st.executeQuery()) {
            while (rs.next()) {
                values.add("{\"id\":" + rs.getInt(1) + ",\"name\":" + quote(rs.getString(2))
                        + ",\"capacity\":" + rs.getInt(3) + "}");
            }
        }
        return array(values);
    }

    private static String classes() throws SQLException {
        List<String> values = new ArrayList<>();
        try (var c = Server.db();
             var st = c.prepareStatement("SELECT id,name,size FROM class_groups ORDER BY name");
             var rs = st.executeQuery()) {
            while (rs.next()) {
                values.add("{\"id\":" + rs.getInt(1) + ",\"name\":" + quote(rs.getString(2))
                        + ",\"size\":" + rs.getInt(3) + "}");
            }
        }
        return array(values);
    }

    private static String teachers() throws SQLException {
        List<String> values = new ArrayList<>();
        try (var c = Server.db();
             var st = c.prepareStatement("SELECT id,full_name FROM teachers ORDER BY full_name");
             var rs = st.executeQuery()) {
            while (rs.next()) {
                values.add("{\"id\":" + rs.getInt(1) + ",\"fullName\":" + quote(rs.getString(2)) + "}");
            }
        }
        return array(values);
    }

    private static String bookings(HttpExchange exchange) throws SQLException {
        var query = exchange.getRequestURI().getRawQuery();
        if (query == null) throw new IllegalArgumentException("from and to dates are required");
        String fromValue = null, toValue = null;
        for (String pair : query.split("&")) {
            String[] parts = pair.split("=", 2);
            String key = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
            String value = parts.length == 2 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "";
            if ("from".equals(key)) fromValue = value;
            if ("to".equals(key)) toValue = value;
        }
        if (fromValue == null || toValue == null) {
            throw new IllegalArgumentException("from and to dates are required");
        }
        LocalDate from = LocalDate.parse(fromValue);
        LocalDate to = LocalDate.parse(toValue);
        if (to.isBefore(from) || from.plusDays(180).isBefore(to)) {
            throw new IllegalArgumentException("Date range must be between 0 and 180 days");
        }

        List<String> values = new ArrayList<>();
        String sql = """
                SELECT b.id,r.name,u.username,s.name,cg.name,t.full_name,b.start_ts,b.end_ts,b.series_id
                FROM bookings b
                JOIN rooms r ON r.id=b.room_id
                JOIN users u ON u.id=b.user_id
                JOIN subjects s ON s.id=b.subject_id
                JOIN class_groups cg ON cg.id=b.class_group_id
                JOIN teachers t ON t.id=b.teacher_id
                WHERE b.start_ts>=? AND b.start_ts<?
                ORDER BY b.start_ts,r.name
                """;
        try (var c = Server.db(); var ps = c.prepareStatement(sql)) {
            ps.setObject(1, from.atStartOfDay());
            ps.setObject(2, to.plusDays(1).atStartOfDay());
            try (var rs = ps.executeQuery()) {
                while (rs.next()) {
                    values.add("{\"id\":" + rs.getInt(1) + ",\"room\":" + quote(rs.getString(2))
                            + ",\"user\":" + quote(rs.getString(3))
                            + ",\"subject\":" + quote(rs.getString(4))
                            + ",\"classGroup\":" + quote(rs.getString(5))
                            + ",\"teacher\":" + quote(rs.getString(6))
                            + ",\"start\":" + quote(rs.getString(7))
                            + ",\"end\":" + quote(rs.getString(8))
                            + ",\"series\":" + (rs.getString(9) != null) + "}");
                }
            }
        }
        return array(values);
    }

    private static String array(List<String> values) {
        return "[" + String.join(",", values) + "]";
    }

    private static String quote(String value) {
        return "\"" + escape(value) + "\"";
    }

    private static String escape(String value) {
        if (value == null) return "";
        var escaped = new StringBuilder(value.length() + 16);
        for (char ch : value.toCharArray()) {
            switch (ch) {
                case '"' -> escaped.append("\\\"");
                case '\\' -> escaped.append("\\\\");
                case '\b' -> escaped.append("\\b");
                case '\f' -> escaped.append("\\f");
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                default -> {
                    if (ch < 0x20) escaped.append(String.format("\\u%04x", (int) ch));
                    else escaped.append(ch);
                }
            }
        }
        return escaped.toString();
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
