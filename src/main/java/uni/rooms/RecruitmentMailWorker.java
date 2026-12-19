package uni.rooms;

import jakarta.mail.Authenticator;
import jakarta.mail.Message;
import jakarta.mail.PasswordAuthentication;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.sql.Connection;
import java.util.Base64;
import java.util.Properties;
import java.util.logging.Level;

final class RecruitmentMailWorker implements Runnable {
    private final RecruitmentService.Database database;

    private RecruitmentMailWorker(RecruitmentService.Database database) {
        this.database = database;
    }

    static void start(RecruitmentService.Database database) {
        Thread worker = new Thread(new RecruitmentMailWorker(database), "recruitment-mail-worker");
        worker.setDaemon(true);
        worker.start();
    }

    @Override
    public void run() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                if (!smtpConfigured() || !hasPendingMail()) {
                    Thread.sleep(5000);
                    continue;
                }
                sendOne();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                RecruitmentService.LOG.log(Level.SEVERE, "Recruitment email worker failed", e);
                sleep(5000);
            }
        }
    }

    private boolean smtpConfigured() {
        return !env("GMAIL_USERNAME").isBlank()
                && !env("GMAIL_APP_PASSWORD").isBlank()
                && !env("MAIL_FROM").isBlank();
    }

    private boolean hasPendingMail() throws Exception {
        try (Connection c = database.connect();
             var ps = c.prepareStatement("""
                     SELECT 1 FROM recruitment_mail_outbox m
                     JOIN applications a ON a.id=m.application_id
                     WHERE m.status='queued' AND m.encrypted_password IS NOT NULL
                       AND a.provision_status='provisioned'
                     LIMIT 1
                     """);
             var rs = ps.executeQuery()) {
            return rs.next();
        }
    }

    private void sendOne() throws Exception {
        String keyValue = env("RECRUITMENT_CREDENTIAL_ENCRYPTION_KEY");
        byte[] key = Base64.getDecoder().decode(keyValue);
        if (key.length != 32) throw new IllegalStateException(
                "RECRUITMENT_CREDENTIAL_ENCRYPTION_KEY must be base64 for 32 random bytes");

        long mailId;
        String applicationId;
        String recipient;
        String username;
        String firstName;
        String encryptedPassword;
        byte[] encrypted;
        byte[] nonce;
        try (Connection c = database.connect();
             var ps = c.prepareStatement("""
                     SELECT m.id,m.application_id,m.recipient,a.generated_email,c.first_name,
                            m.encrypted_password,m.nonce
                     FROM recruitment_mail_outbox m
                     JOIN applications a ON a.id=m.application_id
                     JOIN candidates c ON c.id=a.candidate_id
                     WHERE m.status='queued' AND m.encrypted_password IS NOT NULL
                       AND a.provision_status='provisioned'
                     ORDER BY m.id LIMIT 1
                     """);
             var rs = ps.executeQuery()) {
            if (!rs.next()) return;
            mailId = rs.getLong(1);
            applicationId = rs.getString(2);
            recipient = rs.getString(3);
            username = rs.getString(4);
            firstName = rs.getString(5);
            encrypted = rs.getBytes(6);
            nonce = rs.getBytes(7);
        }

        encryptedPassword = RecruitmentService.decrypt(key, encrypted, nonce);
        try {
            sendMessage(recipient, firstName, username, encryptedPassword);
            try (Connection c = database.connect();
                 var ps = c.prepareStatement("""
                         UPDATE recruitment_mail_outbox
                         SET status='sent',sent_at=CURRENT_TIMESTAMP,encrypted_password=NULL,nonce=NULL,last_error=NULL
                         WHERE id=?
                         """)) {
                ps.setLong(1, mailId);
                ps.executeUpdate();
            }
            System.out.println("Sent enrollment credentials for application " + applicationId);
        } catch (Exception e) {
            try (Connection c = database.connect();
                 var ps = c.prepareStatement("""
                         UPDATE recruitment_mail_outbox
                         SET status='failed',attempts=attempts+1,last_error=?
                         WHERE id=?
                         """)) {
                ps.setString(1, truncate(e.getMessage(), 500));
                ps.setLong(2, mailId);
                ps.executeUpdate();
            }
            RecruitmentService.LOG.log(Level.SEVERE, "Could not send enrollment email for " + applicationId, e);
        } finally {
            java.util.Arrays.fill(encryptedPassword.toCharArray(), '\0');
        }
    }

    private void sendMessage(String recipient, String firstName, String username, String password) throws Exception {
        String host = envOr("GMAIL_SMTP_HOST", "smtp.gmail.com");
        String port = envOr("GMAIL_SMTP_PORT", "587");
        String sender = env("MAIL_FROM");
        String authUser = env("GMAIL_USERNAME");
        String authPassword = env("GMAIL_APP_PASSWORD");
        Properties properties = new Properties();
        properties.put("mail.smtp.auth", "true");
        properties.put("mail.smtp.starttls.enable", "true");
        properties.put("mail.smtp.starttls.required", "true");
        properties.put("mail.smtp.host", host);
        properties.put("mail.smtp.port", port);
        properties.put("mail.smtp.connectiontimeout", "10000");
        properties.put("mail.smtp.timeout", "10000");
        properties.put("mail.smtp.writetimeout", "10000");
        Session session = Session.getInstance(properties, new Authenticator() {
            @Override
            protected PasswordAuthentication getPasswordAuthentication() {
                return new PasswordAuthentication(authUser, authPassword);
            }
        });
        MimeMessage message = new MimeMessage(session);
        message.setFrom(new InternetAddress(sender));
        message.setRecipients(Message.RecipientType.TO, InternetAddress.parse(recipient, true));
        message.setSubject("Your university student account", "UTF-8");
        message.setText("""
                Hello %s,

                Your enrollment has been processed. Use this account to sign in to the university timetable:

                University login: %s
                Temporary password: %s

                You must change this temporary password after your first sign-in.
                This creates a university application login address; it does not provision an external Gmail mailbox.
                """.formatted(firstName, username, password), "UTF-8");
        Transport.send(message);
    }

    private static String env(String name) {
        return System.getenv().getOrDefault(name, "").trim();
    }

    private static String envOr(String name, String fallback) {
        String value = env(name);
        return value.isBlank() ? fallback : value;
    }

    private static String truncate(String value, int maxLength) {
        if (value == null) return "Email delivery failed";
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
