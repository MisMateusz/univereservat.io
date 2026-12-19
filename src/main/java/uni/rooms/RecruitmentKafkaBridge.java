package uni.rooms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Connection;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

final class RecruitmentKafkaBridge {
    private static final String BOOTSTRAP_SERVERS = System.getenv().getOrDefault("KAFKA_BOOTSTRAP_SERVERS", "");
    private static final ObjectMapper JSON = new ObjectMapper();

    private RecruitmentKafkaBridge() {}

    static void start(RecruitmentService.Database database) {
        if (BOOTSTRAP_SERVERS.isBlank()) {
            System.err.println("Recruitment Kafka integration is disabled: KAFKA_BOOTSTRAP_SERVERS is not configured.");
            return;
        }
        Thread publisher = new Thread(() -> publishLoop(database), "recruitment-enrollment-outbox");
        publisher.setDaemon(true);
        publisher.start();
        Thread acknowledgements = new Thread(() -> consumeProvisioned(database), "recruitment-enrollment-acknowledgements");
        acknowledgements.setDaemon(true);
        acknowledgements.start();
    }

    private static void publishLoop(RecruitmentService.Database database) {
        Properties properties = new Properties();
        properties.put("bootstrap.servers", BOOTSTRAP_SERVERS);
        properties.put("key.serializer", StringSerializer.class.getName());
        properties.put("value.serializer", StringSerializer.class.getName());
        properties.put("acks", "all");
        properties.put("enable.idempotence", "true");

        try (var producer = new KafkaProducer<String, String>(properties)) {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    if (!publishPending(database, producer)) Thread.sleep(1500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Exception e) {
                    RecruitmentService.LOG.log(Level.SEVERE, "Could not publish enrollment outbox", e);
                    sleep(3000);
                }
            }
        } catch (Exception e) {
            RecruitmentService.LOG.log(Level.SEVERE, "Enrollment outbox publisher stopped", e);
        }
    }

    private static boolean publishPending(
            RecruitmentService.Database database, KafkaProducer<String, String> producer) throws Exception {
        boolean found = false;
        try (Connection c = database.connect();
             var select = c.prepareStatement("""
                     SELECT id,application_id,payload FROM enrollment_outbox
                     WHERE published_at IS NULL ORDER BY id LIMIT 25
                     """);
             var rows = select.executeQuery()) {
            while (rows.next()) {
                found = true;
                long id = rows.getLong(1);
                String applicationId = rows.getString(2);
                String payload = rows.getString(3);
                producer.send(new ProducerRecord<>(
                        EnrollmentConsumer.REQUEST_TOPIC, applicationId, payload)).get(20, TimeUnit.SECONDS);
                try (var update = c.prepareStatement(
                        "UPDATE enrollment_outbox SET published_at=CURRENT_TIMESTAMP WHERE id=? AND published_at IS NULL")) {
                    update.setLong(1, id);
                    update.executeUpdate();
                }
            }
        }
        return found;
    }

    private static void consumeProvisioned(RecruitmentService.Database database) {
        Properties properties = new Properties();
        properties.put("bootstrap.servers", BOOTSTRAP_SERVERS);
        properties.put("group.id", "recruitment-enrollment-results");
        properties.put("key.deserializer", StringDeserializer.class.getName());
        properties.put("value.deserializer", StringDeserializer.class.getName());
        properties.put("enable.auto.commit", "false");
        properties.put("auto.offset.reset", "earliest");

        try (var consumer = new KafkaConsumer<String, String>(properties)) {
            consumer.subscribe(List.of(EnrollmentConsumer.RESULT_TOPIC));
            System.out.println("Recruitment service subscribed to " + EnrollmentConsumer.RESULT_TOPIC);
            while (!Thread.currentThread().isInterrupted()) {
                var records = consumer.poll(Duration.ofSeconds(1));
                boolean batchSucceeded = true;
                for (var record : records) {
                    try {
                        JsonNode result = JSON.readTree(record.value());
                        String applicationId = required(result, "applicationId");
                        String username = required(result, "username");
                        updateProvisioned(database, applicationId, username);
                    } catch (Exception e) {
                        RecruitmentService.LOG.log(Level.SEVERE, "Could not process student provisioning result", e);
                        consumer.seek(new TopicPartition(record.topic(), record.partition()), record.offset());
                        batchSucceeded = false;
                        break;
                    }
                }
                if (!records.isEmpty() && batchSucceeded) consumer.commitSync();
            }
        } catch (Exception e) {
            RecruitmentService.LOG.log(Level.SEVERE, "Enrollment result consumer stopped", e);
        }
    }

    private static void updateProvisioned(
            RecruitmentService.Database database, String applicationId, String username) throws Exception {
        try (Connection c = database.connect();
             var ps = c.prepareStatement("""
                     UPDATE applications SET generated_email=?,provision_status='provisioned'
                     WHERE id=? AND enrolled=TRUE
                     """)) {
            ps.setString(1, username);
            ps.setString(2, applicationId);
            int updated = ps.executeUpdate();
            if (updated == 1) System.out.println("Student account provisioned for application " + applicationId);
        }
    }

    private static String required(JsonNode event, String field) {
        JsonNode value = event.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException("Enrollment result is missing " + field);
        }
        return value.asText();
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
