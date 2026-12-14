package uni.rooms;

import java.sql.Connection;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;

final class OutboxPublisher implements Runnable {
    private static final String TOPIC = "timetable.booking-events.v1";
    private final String bootstrapServers;

    private OutboxPublisher(String bootstrapServers) {
        this.bootstrapServers = bootstrapServers;
    }

    static void startIfConfigured() {
        String servers = System.getenv("KAFKA_BOOTSTRAP_SERVERS");
        if (servers == null || servers.isBlank()) return;
        Thread publisher = new Thread(new OutboxPublisher(servers), "booking-outbox-publisher");
        publisher.setDaemon(true);
        publisher.start();
    }

    @Override
    public void run() {
        Properties properties = new Properties();
        properties.put("bootstrap.servers", bootstrapServers);
        properties.put("key.serializer", StringSerializer.class.getName());
        properties.put("value.serializer", StringSerializer.class.getName());
        properties.put("acks", "all");
        properties.put("enable.idempotence", "true");

        try (var producer = new KafkaProducer<String, String>(properties)) {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    if (!publishPending(producer)) Thread.sleep(1000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Exception e) {
                    System.err.println("Outbox publisher error: " + e.getMessage());
                    try {
                        Thread.sleep(3000);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                }
            }
        }
    }

    private boolean publishPending(KafkaProducer<String, String> producer) throws Exception {
        boolean found = false;
        try (Connection c = Server.db();
             var select = c.prepareStatement("""
                     SELECT id, aggregate_key, payload
                     FROM event_outbox
                     WHERE published_at IS NULL
                     ORDER BY id
                     LIMIT 50
                     """);
             var rows = select.executeQuery()) {
            while (rows.next()) {
                found = true;
                long id = rows.getLong(1);
                String key = rows.getString(2);
                String payload = rows.getString(3);
                producer.send(new ProducerRecord<>(TOPIC, key, payload)).get(15, TimeUnit.SECONDS);
                try (var update = c.prepareStatement(
                        "UPDATE event_outbox SET published_at=CURRENT_TIMESTAMP WHERE id=? AND published_at IS NULL")) {
                    update.setLong(1, id);
                    update.executeUpdate();
                }
                System.out.println("Published " + TOPIC + " event for booking " + key);
            }
        }
        return found;
    }
}
