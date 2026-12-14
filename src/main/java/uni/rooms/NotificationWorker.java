package uni.rooms;

import java.sql.DriverManager;
import java.time.Duration;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;

public final class NotificationWorker {
    private static final String TOPIC = "timetable.booking-events.v1";
    private static final Pattern EVENT_ID = Pattern.compile("\"eventId\":\"([^\"]+)\"");
    private static final Pattern EVENT_TYPE = Pattern.compile("\"eventType\":\"([^\"]+)\"");

    private NotificationWorker() {}

    public static void main(String[] args) throws Exception {
        String bootstrapServers = required("KAFKA_BOOTSTRAP_SERVERS");
        String dbUrl = required("NOTIFICATION_DB_URL");
        String dbUser = required("NOTIFICATION_DB_USER");
        String dbPassword = System.getenv().getOrDefault("NOTIFICATION_DB_PASS", "");
        initializeDatabase(dbUrl, dbUser, dbPassword);

        Properties properties = new Properties();
        properties.put("bootstrap.servers", bootstrapServers);
        properties.put("group.id", "notification-service");
        properties.put("key.deserializer", StringDeserializer.class.getName());
        properties.put("value.deserializer", StringDeserializer.class.getName());
        properties.put("enable.auto.commit", "false");
        properties.put("auto.offset.reset", "earliest");

        try (var consumer = new KafkaConsumer<String, String>(properties)) {
            consumer.subscribe(java.util.List.of(TOPIC));
            System.out.println("Notification service subscribed to " + TOPIC);
            while (true) {
                var records = consumer.poll(Duration.ofSeconds(1));
                for (var record : records) {
                    persist(dbUrl, dbUser, dbPassword, record.value());
                }
                if (!records.isEmpty()) consumer.commitSync();
            }
        }
    }

    private static void initializeDatabase(String url, String user, String password) throws Exception {
        try (var c = DriverManager.getConnection(url, user, password);
             var st = c.createStatement()) {
            st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS notification_events (
                      event_id CHAR(36) NOT NULL PRIMARY KEY,
                      event_type VARCHAR(100) NOT NULL,
                      payload JSON NOT NULL,
                      received_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                    ) ENGINE=InnoDB
                    """);
        }
    }

    private static void persist(String url, String user, String password, String payload) throws Exception {
        String eventId = capture(EVENT_ID, payload, "eventId");
        String eventType = capture(EVENT_TYPE, payload, "eventType");
        try (var c = DriverManager.getConnection(url, user, password);
             var ps = c.prepareStatement("""
                     INSERT IGNORE INTO notification_events(event_id, event_type, payload)
                     VALUES(?,?,?)
                     """)) {
            ps.setString(1, eventId);
            ps.setString(2, eventType);
            ps.setString(3, payload);
            int inserted = ps.executeUpdate();
            if (inserted == 1) {
                System.out.println("Recorded notification event " + eventType + " (" + eventId + ")");
            }
        }
    }

    private static String capture(Pattern pattern, String value, String field) {
        Matcher matcher = pattern.matcher(value);
        if (!matcher.find()) throw new IllegalArgumentException("Event is missing " + field);
        return matcher.group(1);
    }

    private static String required(String key) {
        String value = System.getenv(key);
        if (value == null || value.isBlank()) throw new IllegalStateException(key + " must be configured");
        return value;
    }
}
