package uni.rooms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

final class EnrollmentConsumer implements Runnable {
    static final String REQUEST_TOPIC = "admissions.student.provision.v1";
    static final String RESULT_TOPIC = "admissions.student.provisioned.v1";
    private static final ObjectMapper JSON = new ObjectMapper();
    private final String bootstrapServers;

    private EnrollmentConsumer(String bootstrapServers) {
        this.bootstrapServers = bootstrapServers;
    }

    static void startIfConfigured() {
        String servers = System.getenv("KAFKA_BOOTSTRAP_SERVERS");
        if (servers == null || servers.isBlank()) return;
        Thread consumer = new Thread(new EnrollmentConsumer(servers), "student-enrollment-consumer");
        consumer.setDaemon(true);
        consumer.start();
    }

    @Override
    public void run() {
        Properties consumerConfig = new Properties();
        consumerConfig.put("bootstrap.servers", bootstrapServers);
        consumerConfig.put("group.id", "timetable-student-enrollment");
        consumerConfig.put("key.deserializer", StringDeserializer.class.getName());
        consumerConfig.put("value.deserializer", StringDeserializer.class.getName());
        consumerConfig.put("enable.auto.commit", "false");
        consumerConfig.put("auto.offset.reset", "earliest");

        Properties producerConfig = new Properties();
        producerConfig.put("bootstrap.servers", bootstrapServers);
        producerConfig.put("key.serializer", StringSerializer.class.getName());
        producerConfig.put("value.serializer", StringSerializer.class.getName());
        producerConfig.put("acks", "all");
        producerConfig.put("enable.idempotence", "true");

        try (var consumer = new KafkaConsumer<String, String>(consumerConfig);
             var producer = new KafkaProducer<String, String>(producerConfig)) {
            consumer.subscribe(List.of(REQUEST_TOPIC));
            System.out.println("Timetable service subscribed to " + REQUEST_TOPIC);
            while (!Thread.currentThread().isInterrupted()) {
                var records = consumer.poll(Duration.ofSeconds(1));
                boolean batchSucceeded = true;
                for (var record : records) {
                    try {
                        String provisioned = provision(record.value());
                        JsonNode result = JSON.readTree(provisioned);
                        producer.send(new ProducerRecord<>(
                                RESULT_TOPIC, result.path("applicationId").asText(), provisioned))
                                .get(15, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        System.err.println("Student provisioning failed: " + e.getMessage());
                        consumer.seek(new TopicPartition(record.topic(), record.partition()), record.offset());
                        batchSucceeded = false;
                        break;
                    }
                }
                if (!records.isEmpty() && batchSucceeded) consumer.commitSync();
            }
        } catch (Exception e) {
            System.err.println("Student enrollment consumer stopped: " + e.getMessage());
        }
    }

    static String provision(String payload) throws Exception {
        JsonNode event = JSON.readTree(payload);
        String applicationId = required(event, "applicationId");
        String baseEmail = required(event, "baseEmail").toLowerCase(java.util.Locale.ROOT);
        String passwordHash = required(event, "passwordHash");
        String displayName = required(event, "fullName");
        if (!baseEmail.matches("[a-z0-9._+-]{1,200}@universitat\\.io")) {
            throw new IllegalArgumentException("Invalid university email address");
        }

        try (Connection c = Server.db()) {
            c.setAutoCommit(false);
            try {
                String existing = existingEnrollment(c, applicationId);
                if (existing != null) {
                    c.commit();
                    return result(applicationId, existing);
                }
                String username = availableEmail(c, baseEmail);
                try (var ps = c.prepareStatement("""
                        INSERT INTO users(
                          username,email,pass_hash,role,must_change_password,recruitment_application_id
                        ) VALUES(?,?,?,'student',TRUE,?)
                        """)) {
                    ps.setString(1, username);
                    ps.setString(2, username);
                    ps.setString(3, passwordHash);
                    ps.setString(4, applicationId);
                    ps.executeUpdate();
                }
                c.commit();
                System.out.println("Provisioned timetable student account for " + applicationId);
                return result(applicationId, username);
            } catch (Exception e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }
    }

    static String availableEmail(Connection c, String baseEmail) throws Exception {
        int at = baseEmail.lastIndexOf('@');
        String local = baseEmail.substring(0, at);
        String domain = baseEmail.substring(at);
        for (int suffix = 1; suffix < 1_000_000; suffix++) {
            String candidate = suffix == 1 ? baseEmail : local + suffix + domain;
            try (var ps = c.prepareStatement("SELECT 1 FROM users WHERE username=? OR email=? LIMIT 1")) {
                ps.setString(1, candidate);
                ps.setString(2, candidate);
                try (var rs = ps.executeQuery()) {
                    if (!rs.next()) return candidate;
                }
            }
        }
        throw new IllegalStateException("Could not allocate a unique university email address");
    }

    private static String existingEnrollment(Connection c, String applicationId) throws Exception {
        try (var ps = c.prepareStatement(
                "SELECT username FROM users WHERE recruitment_application_id=?")) {
            ps.setString(1, applicationId);
            try (var rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }

    private static String result(String applicationId, String username) throws Exception {
        ObjectNode result = JSON.createObjectNode();
        result.put("applicationId", applicationId);
        result.put("username", username);
        return JSON.writeValueAsString(result);
    }

    private static String required(JsonNode event, String field) {
        JsonNode value = event.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException("Enrollment event is missing " + field);
        }
        return value.asText();
    }
}
