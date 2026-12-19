package uni.rooms;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

public final class RecruitmentService {
    static final Logger LOG = Logger.getLogger(RecruitmentService.class.getName());
    static final SecureRandom RANDOM = new SecureRandom();
    static final String DB_URL = System.getenv().getOrDefault(
            "RECRUITMENT_DB_URL", "jdbc:mysql://localhost:3306/recruitment");
    static final String DB_USER = System.getenv().getOrDefault("RECRUITMENT_DB_USER", "recruitment");
    static final String DB_PASSWORD = System.getenv().getOrDefault("RECRUITMENT_DB_PASS", "");
    static final String ADMIN_EMAIL = System.getenv().getOrDefault("RECRUITMENT_ADMIN_EMAIL", "");
    static final String ADMIN_PASSWORD = System.getenv().getOrDefault("RECRUITMENT_ADMIN_PASSWORD", "");

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Database database = new Database(DB_URL, DB_USER, DB_PASSWORD);

    private record Session(String token, String csrf, long userId, boolean admin, String email, long issuedAt) {}
    private record Faculty(long id, String name, double minimum, double reserveFloor) {}
    private record Rule(long id, String subject, String level, double coefficient, boolean required) {}
    private record Candidate(long id, String firstName, String lastName, String email) {}
    private record Application(
            String id, String firstName, String lastName, String email, String faculty,
            String documentId, double score, double maximum, double minimum, double reserveFloor, String decision, boolean enrolled,
            String provisionStatus, String generatedEmail, String mailStatus
    ) {}

    public static void main(String[] args) throws Exception {
        RecruitmentService service = new RecruitmentService();
        service.database.initialize();
        service.database.ensureAdmin(ADMIN_EMAIL, ADMIN_PASSWORD);

        int port = Integer.parseInt(System.getenv().getOrDefault("RECRUITMENT_HTTP_PORT", "8082"));
        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", port), 0);
        server.createContext("/", service::handle);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        System.out.println("Recruitment site listening on port " + port);

        RecruitmentKafkaBridge.start(service.database);
        RecruitmentMailWorker.start(service.database);
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            if (method.equals("GET")) {
                handleGet(exchange, path);
            } else if (method.equals("POST")) {
                handlePost(exchange, path);
            } else {
                respond(exchange, 405, page("Method not allowed", "<p>Use GET or POST.</p>"));
            }
        } catch (BadRequest e) {
            respond(exchange, 400, page("Request not accepted", "<p>" + html(e.getMessage()) + "</p><p><a href=\"/\">Return</a></p>"));
        } catch (Forbidden e) {
            respond(exchange, 403, page("Access denied", "<p>" + html(e.getMessage()) + "</p>"));
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "Recruitment request failed", e);
            respond(exchange, 500, page("Service error", "<p>The request failed. The service logged the error; try again later.</p>"));
        } finally {
            exchange.close();
        }
    }

    private void handleGet(HttpExchange exchange, String path) throws Exception {
        Session session = session(exchange);
        if (path.equals("/health")) {
            respond(exchange, 200, "{\"service\":\"recruitment\",\"status\":\"ok\"}", "application/json; charset=utf-8");
            return;
        }
        if (path.equals("/score.js")) {
            respond(exchange, 200, SCORE_SCRIPT, "text/javascript; charset=utf-8");
            return;
        }
        if (session == null) {
            session = newGuestSession();
            setCookie(exchange, session.token());
        }
        if (path.equals("/")) {
            respond(exchange, 200, page("University Recruitment", session.admin()
                    ? adminDashboard(session)
                    : session.userId() > 0 ? candidateDashboard(session) : loginPage(session)));
        } else if (path.equals("/apply")) {
            requireCandidate(session);
            long facultyId = parseLong(query(exchange, "faculty"), "faculty");
            respond(exchange, 200, page("Apply to a faculty", applicationForm(session, facultyId)));
        } else {
            respond(exchange, 404, page("Not found", "<p><a href=\"/\">Return to the recruitment site</a></p>"));
        }
    }

    private void handlePost(HttpExchange exchange, String path) throws Exception {
        Map<String, String> form = formData(exchange);
        Session session = session(exchange);
        if (session == null || !constantEquals(session.csrf(), form.get("csrf"))) {
            throw new Forbidden("Your session expired. Reload the page and try again.");
        }
        switch (path) {
            case "/candidate/register" -> registerCandidate(exchange, session, form);
            case "/login" -> login(exchange, session, form);
            case "/logout" -> {
                sessions.remove(session.token());
                exchange.getResponseHeaders().add("Set-Cookie", "recruit_session=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict");
                redirect(exchange, "/");
            }
            case "/apply" -> submitApplication(exchange, session, form);
            case "/admin/faculty" -> createFaculty(exchange, session, form);
            case "/admin/faculty-settings" -> saveFacultySettings(exchange, session, form);
            case "/admin/rule" -> saveRule(exchange, session, form);
            case "/admin/decision" -> setDecision(exchange, session, form);
            case "/admin/enroll" -> enroll(exchange, session, form);
            case "/admin/delete-application" -> deleteApplication(exchange, session, form);
            case "/admin/delete-candidate" -> deleteCandidate(exchange, session, form);
            case "/admin/delete-all" -> deleteAllCandidates(exchange, session, form);
            case "/admin/retry-email" -> retryEmail(exchange, session, form);
            default -> respond(exchange, 404, page("Not found", "<p><a href=\"/\">Return</a></p>"));
        }
    }

    private void registerCandidate(HttpExchange exchange, Session guest, Map<String, String> form) throws Exception {
        String firstName = required(form, "first_name", "First name");
        String lastName = required(form, "last_name", "Surname");
        if (!validPersonName(firstName) || !validPersonName(lastName)) {
            throw new BadRequest("Names may contain letters, spaces, apostrophes, periods, and hyphens.");
        }
        String email = normalizeEmail(required(form, "email", "Email"));
        String password = form.getOrDefault("password", "");
        if (!validEmail(email)) {
            throw new BadRequest("Enter a valid email address.");
        }
        validatePassword(password);
        long candidateId;
        try (Connection c = database.connect();
             var ps = c.prepareStatement("""
                     INSERT INTO candidates(first_name,last_name,email,password_hash)
                     VALUES(?,?,?,?)
                     """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, firstName);
            ps.setString(2, lastName);
            ps.setString(3, email);
            ps.setString(4, hash(password));
            ps.executeUpdate();
            try (var keys = ps.getGeneratedKeys()) {
                if (!keys.next()) throw new SQLException("Candidate account id was not generated");
                candidateId = keys.getLong(1);
            }
        } catch (SQLException e) {
            if (isDuplicate(e)) throw new BadRequest("An account already exists for this email.");
            throw e;
        }
        Session authenticated = newSession(candidateId, false, email);
        sessions.remove(guest.token());
        setCookie(exchange, authenticated.token());
        redirect(exchange, "/");
    }

    private void login(HttpExchange exchange, Session guest, Map<String, String> form) throws Exception {
        String email = normalizeEmail(required(form, "email", "Email"));
        String password = form.getOrDefault("password", "");
        Session authenticated;
        try (Connection c = database.connect();
             var adminQuery = c.prepareStatement("SELECT id,password_hash FROM recruitment_admins WHERE email=?")) {
            adminQuery.setString(1, email);
            try (var rs = adminQuery.executeQuery()) {
                if (rs.next() && check(password, rs.getString(2))) {
                    authenticated = newSession(rs.getLong(1), true, email);
                    sessions.remove(guest.token());
                    setCookie(exchange, authenticated.token());
                    redirect(exchange, "/");
                    return;
                }
            }
            try (var candidateQuery = c.prepareStatement(
                    "SELECT id,password_hash FROM candidates WHERE email=?")) {
                candidateQuery.setString(1, email);
                try (var rs = candidateQuery.executeQuery()) {
                    if (rs.next() && check(password, rs.getString(2))) {
                        authenticated = newSession(rs.getLong(1), false, email);
                        sessions.remove(guest.token());
                        setCookie(exchange, authenticated.token());
                        redirect(exchange, "/");
                        return;
                    }
                }
            }
        }
        throw new BadRequest("Email or password is incorrect.");
    }

    private void submitApplication(HttpExchange exchange, Session session, Map<String, String> form) throws Exception {
        requireCandidate(session);
        long facultyId = parseLong(form.get("faculty_id"), "faculty");
        String documentId = required(form, "document_id", "Matura document ID");
        if (documentId.length() > 100 || documentId.chars().anyMatch(Character::isISOControl)) {
            throw new BadRequest("Matura document ID must be 100 characters or fewer and contain no control characters.");
        }
        Faculty faculty = database.faculty(facultyId);
        if (faculty == null) throw new BadRequest("The selected faculty no longer exists.");
        List<Rule> rules = database.rules(facultyId);
        if (rules.isEmpty()) throw new BadRequest("This faculty has not configured its matura scoring rules yet.");

        List<MaturaScoring.SubjectRule> scoringRules = rules.stream()
                .map(rule -> new MaturaScoring.SubjectRule(
                        rule.id(), rule.subject(), rule.level(), rule.coefficient(), rule.coefficient() > 0, rule.required()))
                .toList();
        Map<Long, String> submittedScores = new HashMap<>();
        for (Rule rule : rules) submittedScores.put(rule.id(), form.getOrDefault("score_" + rule.id(), ""));
        MaturaScoring.Result result;
        try {
            result = MaturaScoring.calculate(scoringRules, submittedScores);
        } catch (IllegalArgumentException e) {
            throw new BadRequest(e.getMessage());
        }

        String applicationId = UUID.randomUUID().toString();
        try (Connection c = database.connect()) {
            c.setAutoCommit(false);
            try {
                try (var ps = c.prepareStatement("""
                        INSERT INTO applications(
                          id,candidate_id,faculty_id,matura_document_id,score_points,maximum_points
                        ) VALUES(?,?,?,?,?,?)
                        """)) {
                    ps.setString(1, applicationId);
                    ps.setLong(2, session.userId());
                    ps.setLong(3, facultyId);
                    ps.setString(4, documentId);
                    ps.setDouble(5, result.points());
                    ps.setDouble(6, result.maximum());
                    ps.executeUpdate();
                }
                try (var ps = c.prepareStatement("""
                        INSERT INTO application_scores(
                          application_id,subject,exam_level,score_percent,coefficient_snapshot,points
                        ) VALUES(?,?,?,?,?,?)
                        """)) {
                    for (MaturaScoring.ExamScore score : result.exams()) {
                        ps.setString(1, applicationId);
                        ps.setString(2, score.subject());
                        ps.setString(3, score.level());
                        ps.setDouble(4, score.percent());
                        ps.setDouble(5, score.coefficient());
                        ps.setDouble(6, score.points());
                        ps.addBatch();
                    }
                    ps.executeBatch();
                }
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                if (isDuplicate(e)) throw new BadRequest("You already submitted an application to this faculty.");
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }
        redirect(exchange, "/");
    }

    private void createFaculty(HttpExchange exchange, Session session, Map<String, String> form) throws Exception {
        requireAdmin(session);
        String name = required(form, "name", "Faculty name");
        double minimum = nonNegative(form.get("minimum_points"), "Minimum points");
        double reserve = nonNegative(form.get("reserve_floor"), "Reserve-list floor");
        if (name.length() > 120 || reserve > minimum) {
            throw new BadRequest("Faculty name must be at most 120 characters and reserve floor cannot exceed minimum points.");
        }
        try (Connection c = database.connect();
             var ps = c.prepareStatement("""
                     INSERT INTO faculties(name,minimum_points,reserve_floor)
                     VALUES(?,?,?)
                     """)) {
            ps.setString(1, name);
            ps.setDouble(2, minimum);
            ps.setDouble(3, reserve);
            ps.executeUpdate();
        } catch (SQLException e) {
            if (isDuplicate(e)) throw new BadRequest("A faculty with that name already exists.");
            throw e;
        }
        redirect(exchange, "/");
    }

    private void saveFacultySettings(HttpExchange exchange, Session session, Map<String, String> form) throws Exception {
        requireAdmin(session);
        long facultyId = parseLong(form.get("faculty_id"), "faculty");
        double minimum = nonNegative(form.get("minimum_points"), "Minimum points");
        double reserve = nonNegative(form.get("reserve_floor"), "Reserve-list floor");
        if (reserve > minimum) throw new BadRequest("Reserve-list floor cannot be higher than the minimum points.");
        try (Connection c = database.connect();
             var ps = c.prepareStatement("UPDATE faculties SET minimum_points=?,reserve_floor=? WHERE id=?")) {
            ps.setDouble(1, minimum);
            ps.setDouble(2, reserve);
            ps.setLong(3, facultyId);
            if (ps.executeUpdate() == 0) throw new BadRequest("Faculty not found.");
        }
        redirect(exchange, "/");
    }

    private void saveRule(HttpExchange exchange, Session session, Map<String, String> form) throws Exception {
        requireAdmin(session);
        long facultyId = parseLong(form.get("faculty_id"), "faculty");
        String subject = required(form, "subject", "Subject");
        if (subject.length() > 100 || subject.chars().anyMatch(Character::isISOControl)) {
            throw new BadRequest("Subject must be 100 characters or fewer and contain no control characters.");
        }
        String level = form.getOrDefault("exam_level", "");
        if (!List.of("basic", "extended", "oral").contains(level)) throw new BadRequest("Choose a valid exam level.");
        double coefficient = nonNegative(form.get("coefficient"), "Coefficient");
        if (coefficient > 10) throw new BadRequest("Coefficient must not exceed 10.");
        boolean included = "on".equals(form.get("included"));
        boolean required = "on".equals(form.get("required"));
        long ruleId = optionalLong(form.get("rule_id"));
        if (!included) coefficient = 0;
        try (Connection c = database.connect()) {
            if (ruleId > 0) {
                try (var ps = c.prepareStatement("""
                        UPDATE faculty_exam_rules
                        SET subject=?,exam_level=?,coefficient=?,included=?,required=?
                        WHERE id=? AND faculty_id=?
                        """)) {
                    ps.setString(1, subject);
                    ps.setString(2, level);
                    ps.setDouble(3, coefficient);
                    ps.setBoolean(4, included);
                    ps.setBoolean(5, required);
                    ps.setLong(6, ruleId);
                    ps.setLong(7, facultyId);
                    if (ps.executeUpdate() == 0) throw new BadRequest("Scoring rule not found.");
                }
            } else {
                try (var ps = c.prepareStatement("""
                        INSERT INTO faculty_exam_rules(faculty_id,subject,exam_level,coefficient,included,required)
                        VALUES(?,?,?,?,?,?)
                        """)) {
                    ps.setLong(1, facultyId);
                    ps.setString(2, subject);
                    ps.setString(3, level);
                    ps.setDouble(4, coefficient);
                    ps.setBoolean(5, included);
                    ps.setBoolean(6, required);
                    ps.executeUpdate();
                } catch (SQLException e) {
                    if (isDuplicate(e)) throw new BadRequest("That subject and exam level is already configured.");
                    throw e;
                }
            }
        }
        redirect(exchange, "/");
    }

    private void setDecision(HttpExchange exchange, Session session, Map<String, String> form) throws Exception {
        requireAdmin(session);
        String applicationId = required(form, "application_id", "Application");
        String decision = form.getOrDefault("decision", "");
        if (!List.of("pending", "accepted", "declined", "reserve").contains(decision)) {
            throw new BadRequest("Choose a valid application decision.");
        }
        try (Connection c = database.connect();
             var ps = c.prepareStatement("UPDATE applications SET decision=? WHERE id=? AND enrolled=FALSE")) {
            ps.setString(1, decision);
            ps.setString(2, applicationId);
            if (ps.executeUpdate() == 0) throw new BadRequest("Application not found or already enrolled.");
        }
        redirect(exchange, "/");
    }

    private void enroll(HttpExchange exchange, Session session, Map<String, String> form) throws Exception {
        requireAdmin(session);
        String applicationId = required(form, "application_id", "Application");
        String encryptionKey = System.getenv().getOrDefault("RECRUITMENT_CREDENTIAL_ENCRYPTION_KEY", "");
        if (encryptionKey.isBlank()) {
            throw new BadRequest("Enrollment is paused until RECRUITMENT_CREDENTIAL_ENCRYPTION_KEY is configured.");
        }
        byte[] key;
        try {
            key = Base64.getDecoder().decode(encryptionKey);
        } catch (IllegalArgumentException e) {
            throw new BadRequest("RECRUITMENT_CREDENTIAL_ENCRYPTION_KEY must be base64 for 32 random bytes.");
        }
        if (key.length != 32) throw new BadRequest("RECRUITMENT_CREDENTIAL_ENCRYPTION_KEY must be base64 for 32 random bytes.");

        String temporaryPassword = temporaryPassword();
        try (Connection c = database.connect()) {
            c.setAutoCommit(false);
            try {
                String fullName;
                String personalEmail;
                String baseEmail;
                try (var ps = c.prepareStatement("""
                        SELECT c.first_name,c.last_name,c.email
                        FROM applications a JOIN candidates c ON c.id=a.candidate_id
                        WHERE a.id=? AND a.decision='accepted' AND a.enrolled=FALSE
                        FOR UPDATE
                        """)) {
                    ps.setString(1, applicationId);
                    try (var rs = ps.executeQuery()) {
                        if (!rs.next()) throw new BadRequest("Only accepted, not-yet-enrolled candidates can be enrolled.");
                        fullName = rs.getString(1) + " " + rs.getString(2);
                        personalEmail = rs.getString(3);
                    }
                }
                baseEmail = universityEmail(fullName);
                String passwordHash = hash(temporaryPassword);
                var event = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
                event.put("applicationId", applicationId);
                event.put("fullName", fullName);
                event.put("baseEmail", baseEmail);
                event.put("passwordHash", passwordHash);
                try (var ps = c.prepareStatement("""
                        INSERT INTO enrollment_outbox(application_id,payload) VALUES(?,?)
                        """)) {
                    ps.setString(1, applicationId);
                    ps.setString(2, event.toString());
                    ps.executeUpdate();
                }
                var encrypted = encrypt(key, temporaryPassword);
                try (var ps = c.prepareStatement("""
                        INSERT INTO recruitment_mail_outbox(
                          application_id,recipient,encrypted_password,nonce,status
                        ) VALUES(?,?,?,?,'queued')
                        """)) {
                    ps.setString(1, applicationId);
                    ps.setString(2, personalEmail);
                    ps.setBytes(3, encrypted[0]);
                    ps.setBytes(4, encrypted[1]);
                    ps.executeUpdate();
                }
                try (var ps = c.prepareStatement(
                        "UPDATE applications SET enrolled=TRUE,provision_status='queued' WHERE id=?")) {
                    ps.setString(1, applicationId);
                    ps.executeUpdate();
                }
                c.commit();
            } catch (Exception e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }
        redirect(exchange, "/");
    }

    private void deleteApplication(HttpExchange exchange, Session session, Map<String, String> form) throws Exception {
        requireAdmin(session);
        String id = required(form, "application_id", "Application");
        try (Connection c = database.connect()) {
            c.setAutoCommit(false);
            try {
                preventDeletingPendingEnrollment(c, "a.id=?", id);
                try (var outbox = c.prepareStatement("DELETE FROM enrollment_outbox WHERE application_id=?")) {
                    outbox.setString(1, id);
                    outbox.executeUpdate();
                }
                try (var ps = c.prepareStatement("DELETE FROM applications WHERE id=?")) {
                    ps.setString(1, id);
                    if (ps.executeUpdate() == 0) throw new BadRequest("Application not found.");
                }
                c.commit();
            } catch (Exception e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }
        redirect(exchange, "/");
    }

    private void deleteCandidate(HttpExchange exchange, Session session, Map<String, String> form) throws Exception {
        requireAdmin(session);
        long candidateId = parseLong(form.get("candidate_id"), "candidate");
        try (Connection c = database.connect()) {
            c.setAutoCommit(false);
            try {
                preventDeletingPendingEnrollment(c, "a.candidate_id=?", candidateId);
                try (var outbox = c.prepareStatement(
                        "DELETE o FROM enrollment_outbox o JOIN applications a ON a.id=o.application_id WHERE a.candidate_id=?")) {
                    outbox.setLong(1, candidateId);
                    outbox.executeUpdate();
                }
                try (var ps = c.prepareStatement("DELETE FROM candidates WHERE id=?")) {
                    ps.setLong(1, candidateId);
                    if (ps.executeUpdate() == 0) throw new BadRequest("Candidate not found.");
                }
                c.commit();
            } catch (Exception e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }
        redirect(exchange, "/");
    }

    private void deleteAllCandidates(HttpExchange exchange, Session session, Map<String, String> form) throws Exception {
        requireAdmin(session);
        if (!"DELETE ALL CANDIDATES".equals(form.get("confirmation"))) {
            throw new BadRequest("Type DELETE ALL CANDIDATES to confirm.");
        }
        try (Connection c = database.connect()) {
            c.setAutoCommit(false);
            try {
                preventDeletingPendingEnrollment(c, "1=1", null);
                try (var st = c.createStatement()) {
                    st.executeUpdate("DELETE FROM recruitment_mail_outbox");
                    st.executeUpdate("DELETE FROM enrollment_outbox");
                    st.executeUpdate("DELETE FROM candidates");
                }
                c.commit();
            } catch (Exception e) {
                c.rollback();
                throw e;
            } finally {
                c.setAutoCommit(true);
            }
        }
        redirect(exchange, "/");
    }

    private static void preventDeletingPendingEnrollment(Connection c, String filter, Object value) throws Exception {
        try (var ps = c.prepareStatement("""
                SELECT a.id FROM applications a
                WHERE a.enrolled=TRUE AND COALESCE(a.provision_status,'queued')<>'provisioned' AND
                """ + filter + " LIMIT 1")) {
            if (value instanceof String text) ps.setString(1, text);
            else if (value instanceof Long number) ps.setLong(1, number);
            try (var rs = ps.executeQuery()) {
                if (rs.next()) {
                    throw new BadRequest("An enrollment is still being provisioned. Retry deletion after its status is updated.");
                }
            }
        }
    }

    private void retryEmail(HttpExchange exchange, Session session, Map<String, String> form) throws Exception {
        requireAdmin(session);
        String id = required(form, "application_id", "Application");
        try (Connection c = database.connect();
             var ps = c.prepareStatement("""
                     UPDATE recruitment_mail_outbox SET status='queued',last_error=NULL
                     WHERE application_id=? AND encrypted_password IS NOT NULL
                     """)) {
            ps.setString(1, id);
            if (ps.executeUpdate() == 0) throw new BadRequest("No queued credential email is available to retry.");
        }
        redirect(exchange, "/");
    }

    private String loginPage(Session session) {
        return """
                <main>
                  <h1>University recruitment</h1>
                  <p>Sign in to track your applications, or create a candidate profile.</p>
                  <section class="grid">
                    <form method="post" action="/login">
                      %s<h2>Sign in</h2>
                      <label>Email<input name="email" type="email" required autocomplete="username"></label>
                      <label>Password<input name="password" type="password" required autocomplete="current-password"></label>
                      <button>Sign in</button>
                    </form>
                    <form method="post" action="/candidate/register">
                      %s<h2>Candidate profile</h2>
                      <label>First name<input name="first_name" maxlength="80" required autocomplete="given-name"></label>
                      <label>Surname<input name="last_name" maxlength="80" required autocomplete="family-name"></label>
                      <label>Personal email<input name="email" type="email" maxlength="254" required autocomplete="email"></label>
                      <label>Password<input name="password" type="password" minlength="12" maxlength="100" required autocomplete="new-password"></label>
                      <button>Create profile</button>
                    </form>
                  </section>
                  <p class="notice">Candidate profiles are only for recruitment. They do not create a timetable account. Matura document IDs and results are visible only to authorized admissions staff. Do not upload documents or enter a national identification number.</p>
                </main>
                """.formatted(csrf(session), csrf(session));
    }

    private String candidateDashboard(Session session) throws Exception {
        Candidate candidate = database.candidate(session.userId());
        if (candidate == null) return "<main><h1>Profile unavailable</h1><p>Contact admissions administration.</p></main>";
        List<Faculty> faculties = database.faculties();
        List<Application> applications = database.applicationsForCandidate(candidate.id());
        StringBuilder content = new StringBuilder("<main><header><div><h1>Candidate profile</h1><p>")
                .append(html(candidate.firstName())).append(" ").append(html(candidate.lastName()))
                .append(" · ").append(html(candidate.email())).append("</p></div>")
                .append(logoutForm(session)).append("</header><section><h2>Apply to a faculty</h2>");
        if (faculties.isEmpty()) {
            content.append("<p>Applications are not open yet. Check back later.</p>");
        } else {
            content.append("<ul class=\"faculty-list\">");
            for (Faculty faculty : faculties) {
                content.append("<li><strong>").append(html(faculty.name())).append("</strong> ")
                        .append("<span>Minimum points: ").append(fmt(faculty.minimum())).append("</span> ")
                        .append("<a class=\"button\" href=\"/apply?faculty=").append(faculty.id())
                        .append("\">Apply</a></li>");
            }
            content.append("</ul>");
        }
        content.append("</section><section><h2>Your applications</h2>");
        if (applications.isEmpty()) {
            content.append("<p>No applications submitted yet.</p>");
        } else {
            content.append("<div class=\"cards\">");
            for (Application app : applications) {
                content.append("<article><h3>").append(html(app.faculty())).append("</h3>")
                        .append("<p>Score: <strong>").append(fmt(app.score())).append(" / ")
                        .append(fmt(app.maximum())).append("</strong></p><p>Status: <span class=\"badge\">")
                        .append(html(capitalize(app.decision()))).append("</span></p>");
                if (app.enrolled()) content.append("<p>Enrollment account setup: ").append(html(app.provisionStatus())).append("</p>");
                content.append("</article>");
            }
            content.append("</div>");
        }
        return content.append("</section></main>").toString();
    }

    private String applicationForm(Session session, long facultyId) throws Exception {
        Faculty faculty = database.faculty(facultyId);
        if (faculty == null) throw new BadRequest("The selected faculty does not exist.");
        List<Rule> rules = database.rules(facultyId);
        if (rules.stream().noneMatch(rule -> rule.coefficient() > 0)) {
            throw new BadRequest("This faculty has not configured matura subjects yet.");
        }
        StringBuilder body = new StringBuilder("<main><a href=\"/\">← Back to profile</a><h1>Apply: ")
                .append(html(faculty.name())).append("</h1><p>Minimum points: ")
                .append(fmt(faculty.minimum())).append("; reserve-list floor: ").append(fmt(faculty.reserveFloor()))
                .append(". The displayed score is an estimate; admissions staff make the decision.</p>")
                .append("<form method=\"post\" action=\"/apply\" id=\"application-form\">")
                .append(csrf(session)).append("<input type=\"hidden\" name=\"faculty_id\" value=\"")
                .append(faculty.id()).append("\"><label>Matura document ID<input name=\"document_id\" maxlength=\"100\" required></label>")
                .append("<h2>Matura results</h2><table><thead><tr><th>Subject</th><th>Level</th><th>Weight</th><th>Score %</th></tr></thead><tbody>");
        for (Rule rule : rules) {
            if (rule.coefficient() <= 0) continue;
            body.append("<tr><td>").append(html(rule.subject()))
                    .append(rule.required() ? " <span class=\"required\">required</span>" : " <span>optional</span>")
                    .append("</td><td>").append(html(rule.level())).append("</td><td>")
                    .append(fmt(rule.coefficient())).append("</td><td><input class=\"exam-score\" type=\"number\" min=\"0\" max=\"100\" step=\"0.01\" name=\"score_")
                    .append(rule.id()).append("\" data-weight=\"").append(rule.coefficient()).append("\" ")
                    .append(rule.required() ? "required" : "").append("></td></tr>");
        }
        return body.append("</tbody></table><p>Estimated points: <strong id=\"estimated-score\">0</strong></p>")
                .append("<button type=\"submit\">Submit application</button></form>")
                .append("<script src=\"/score.js\" defer></script></main>")
                .toString();
    }

    private String adminDashboard(Session session) throws Exception {
        List<Faculty> faculties = database.faculties();
        List<Application> applications = database.allApplications();
        StringBuilder body = new StringBuilder("<main><header><div><h1>Admissions administration</h1><p>")
                .append(html(session.email())).append("</p></div>").append(logoutForm(session))
                .append("</header><section><h2>Faculties and scoring rules</h2>")
                .append("""
                    <form class="inline-form" method="post" action="/admin/faculty">
                    %s<label>Faculty name<input name="name" maxlength="120" required></label>
                    <label>Minimum points<input name="minimum_points" type="number" min="0" step="0.01" value="0" required></label>
                    <label>Reserve-list floor<input name="reserve_floor" type="number" min="0" step="0.01" value="0" required></label>
                    <button>Add faculty</button></form>
                    """.formatted(csrf(session)));
        for (Faculty faculty : faculties) {
            body.append("<article class=\"faculty-admin\"><h3>").append(html(faculty.name())).append("</h3>")
                    .append("<form class=\"inline-form\" method=\"post\" action=\"/admin/faculty-settings\">")
                    .append(csrf(session)).append("<input type=\"hidden\" name=\"faculty_id\" value=\"").append(faculty.id()).append("\">")
                    .append("<label>Minimum points<input type=\"number\" min=\"0\" step=\"0.01\" name=\"minimum_points\" value=\"")
                    .append(fmt(faculty.minimum())).append("\" required></label><label>Reserve-list floor<input type=\"number\" min=\"0\" step=\"0.01\" name=\"reserve_floor\" value=\"")
                    .append(fmt(faculty.reserveFloor())).append("\" required></label><button>Save thresholds</button></form>")
                    .append("<h4>Subject rules</h4><div class=\"cards\">");
            for (Rule rule : database.rules(faculty.id())) {
                body.append(ruleForm(session, faculty, rule));
            }
            body.append(ruleForm(session, faculty, null)).append("</div></article>");
        }
        body.append("</section><section><h2>Applications</h2>");
        if (applications.isEmpty()) body.append("<p>No applications yet.</p>");
        else {
            body.append("<div class=\"table-scroll\"><table><thead><tr><th>Candidate</th><th>Contact</th><th>Faculty</th><th>Matura document ID</th><th>Points</th><th>Decision</th><th>Enrollment / email</th><th>Actions</th></tr></thead><tbody>");
            for (Application app : applications) {
                body.append("<tr><td>").append(html(app.firstName())).append(" ").append(html(app.lastName()))
                        .append("</td><td>").append(html(app.email())).append("</td><td>").append(html(app.faculty()))
                        .append("</td><td>").append(html(app.documentId())).append("</td><td>")
                        .append(fmt(app.score())).append(" / ").append(fmt(app.maximum())).append("<br>")
                        .append(app.score() >= app.minimum() ? "At/above minimum" :
                                app.score() >= app.reserveFloor() ? "Within reserve band" : "Below reserve band")
                        .append("<br><details><summary>Exam breakdown</summary>")
                        .append(database.examBreakdown(app.id())).append("</details></td><td>")
                        .append("<form method=\"post\" action=\"/admin/decision\">").append(csrf(session))
                        .append("<input type=\"hidden\" name=\"application_id\" value=\"").append(html(app.id())).append("\">")
                        .append("<select name=\"decision\">");
                for (String decision : List.of("pending", "accepted", "declined", "reserve")) {
                    body.append("<option value=\"").append(decision).append("\" ")
                            .append(decision.equals(app.decision()) ? "selected" : "").append(">")
                            .append(capitalize(decision)).append("</option>");
                }
                body.append("</select><button>Save</button></form></td><td>")
                        .append(html(app.provisionStatus()));
                if (!app.generatedEmail().isBlank()) {
                    body.append("<br>Account: ").append(html(app.generatedEmail()))
                            .append("<br>Email: ").append(html(app.mailStatus()));
                }
                body.append("</td><td class=\"actions\">");
                if (app.decision().equals("accepted") && !app.enrolled()) {
                    body.append("<form method=\"post\" action=\"/admin/enroll\">").append(csrf(session))
                            .append("<input type=\"hidden\" name=\"application_id\" value=\"").append(html(app.id()))
                            .append("\"><button>Enroll student</button></form>");
                }
                if (app.enrolled() && (app.mailStatus().equals("failed") || app.mailStatus().equals("queued"))) {
                    body.append("<form method=\"post\" action=\"/admin/retry-email\">").append(csrf(session))
                            .append("<input type=\"hidden\" name=\"application_id\" value=\"").append(html(app.id()))
                            .append("\"><button>Retry email</button></form>");
                }
                body.append("<form method=\"post\" action=\"/admin/delete-application\" onsubmit=\"return confirm('Delete this application?')\">")
                        .append(csrf(session)).append("<input type=\"hidden\" name=\"application_id\" value=\"")
                        .append(html(app.id())).append("\"><button class=\"danger\">Delete application</button></form></td></tr>");
            }
            body.append("</tbody></table></div>");
        }
        body.append("</section><section><h2>Candidate profiles</h2>");
        List<Candidate> candidates = database.allCandidates();
        if (candidates.isEmpty()) body.append("<p>No candidate profiles.</p>");
        else {
            body.append("<ul>");
            for (Candidate candidate : candidates) {
                body.append("<li>").append(html(candidate.firstName())).append(" ").append(html(candidate.lastName()))
                        .append(" — ").append(html(candidate.email())).append(" <form class=\"inline\" method=\"post\" action=\"/admin/delete-candidate\" onsubmit=\"return confirm('Delete this candidate and all applications?')\">")
                        .append(csrf(session)).append("<input type=\"hidden\" name=\"candidate_id\" value=\"")
                        .append(candidate.id()).append("\"><button class=\"danger\">Delete profile</button></form></li>");
            }
            body.append("</ul>");
        }
        return body.append("""
                <form method="post" action="/admin/delete-all" class="danger-zone">
                  %s<label>Type DELETE ALL CANDIDATES to clear all candidate profiles and applications
                    <input name="confirmation" required autocomplete="off"></label>
                  <button class="danger">Delete all candidates</button>
                </form></section></main>
                """.formatted(csrf(session))).toString();
    }

    private String ruleForm(Session session, Faculty faculty, Rule rule) {
        boolean newRule = rule == null;
        return "<form class=\"rule-card\" method=\"post\" action=\"/admin/rule\">"
                + csrf(session) + "<input type=\"hidden\" name=\"faculty_id\" value=\"" + faculty.id() + "\">"
                + (newRule ? "" : "<input type=\"hidden\" name=\"rule_id\" value=\"" + rule.id() + "\">")
                + "<label>Subject<input name=\"subject\" maxlength=\"100\" value=\""
                + (newRule ? "" : html(rule.subject())) + "\" required></label>"
                + "<label>Level<select name=\"exam_level\">"
                + option("basic", "Basic", rule == null ? "" : rule.level())
                + option("extended", "Extended", rule == null ? "" : rule.level())
                + option("oral", "Oral", rule == null ? "" : rule.level())
                + "</select></label><label>Coefficient<input type=\"number\" min=\"0\" max=\"10\" step=\"0.01\" name=\"coefficient\" value=\""
                + (newRule ? "0" : fmt(rule.coefficient())) + "\" required></label>"
                + "<label class=\"check\"><input type=\"checkbox\" name=\"included\" "
                + (!newRule && rule.coefficient() > 0 ? "checked" : "") + "> Count this exam</label>"
                + "<label class=\"check\"><input type=\"checkbox\" name=\"required\" "
                + (!newRule && rule.required() ? "checked" : "") + "> Required</label>"
                + "<button>" + (newRule ? "Add subject rule" : "Save subject rule") + "</button></form>";
    }

    private static String option(String value, String label, String selected) {
        return "<option value=\"" + value + "\" " + (value.equals(selected) ? "selected" : "") + ">" + label + "</option>";
    }

    private String csrf(Session session) {
        return "<input type=\"hidden\" name=\"csrf\" value=\"" + html(session.csrf()) + "\">";
    }

    private String logoutForm(Session session) {
        return "<form method=\"post\" action=\"/logout\">" + csrf(session) + "<button class=\"secondary\">Sign out</button></form>";
    }

    private static String page(String title, String body) {
        return """
                <!doctype html><html lang="en"><head><meta charset="utf-8">
                <meta name="viewport" content="width=device-width, initial-scale=1">
                <title>%s</title><style>%s</style></head><body>%s</body></html>
                """.formatted(html(title), CSS, body);
    }

    private static final String SCORE_SCRIPT = """
            const scores = [...document.querySelectorAll('.exam-score')];
            function calculateEstimate() {
              let total = 0;
              for (const score of scores) {
                if (score.value) total += Number(score.value) * Number(score.dataset.weight);
              }
              document.querySelector('#estimated-score').textContent = total.toFixed(2);
            }
            scores.forEach(score => score.addEventListener('input', calculateEstimate));
            """;

    private static final String CSS = """
            :root{font-family:Segoe UI,Arial,sans-serif;color:#14233b;background:#f3f6fb}
            *{box-sizing:border-box}body{margin:0}main{max-width:1180px;margin:32px auto;padding:0 20px}
            h1{margin:.2em 0}section,form,article{background:white;border:1px solid #dce4ef;border-radius:10px;padding:18px;margin:16px 0}
            .grid,.cards{display:grid;grid-template-columns:repeat(auto-fit,minmax(280px,1fr));gap:14px}
            label{display:block;font-weight:600;margin:12px 0}input,select{display:block;width:100%;margin-top:5px;padding:10px;border:1px solid #aebbd0;border-radius:6px;font:inherit}
            input[type=checkbox]{display:inline;width:auto}.check{display:flex;align-items:center;gap:8px}
            button,.button{display:inline-block;background:#1457b7;color:white;border:0;border-radius:6px;padding:10px 15px;font:inherit;text-decoration:none;cursor:pointer}
            .secondary{background:#50627a}.danger{background:#a52a35}.notice{background:#fff8df;padding:14px;border-radius:8px}
            header{display:flex;align-items:center;justify-content:space-between;gap:16px}
            header form,td form{margin:0;padding:0;border:0}.inline-form{display:flex;flex-wrap:wrap;align-items:end;gap:12px}
            .inline-form label{flex:1;min-width:170px}.faculty-list li{padding:10px;border-bottom:1px solid #e1e7ef}
            .faculty-list span{margin:0 12px}.faculty-admin{margin:18px 0}
            .rule-card{min-width:260px}.table-scroll{overflow:auto}table{width:100%;border-collapse:collapse;min-width:940px}
            th,td{text-align:left;vertical-align:top;padding:10px;border-bottom:1px solid #dce4ef}
            th{background:#edf2f8}.actions{display:grid;gap:8px}.actions form{margin:0}
            .badge{display:inline-block;padding:4px 10px;background:#e8eef8;border-radius:20px}
            .required{color:#a52a35;font-size:.86em}.danger-zone{border-color:#a52a35}
            .inline{display:inline}.rule-card button{margin-top:8px}
            @media(max-width:650px){main{margin:12px auto;padding:0 10px}header{align-items:flex-start}}
            """;

    private Session session(HttpExchange exchange) {
        String cookie = exchange.getRequestHeaders().getFirst("Cookie");
        if (cookie == null) return null;
        for (String part : cookie.split(";")) {
            String[] pair = part.trim().split("=", 2);
            if (pair.length == 2 && pair[0].equals("recruit_session")) {
                Session found = sessions.get(pair[1]);
                if (found != null && System.currentTimeMillis() - found.issuedAt() > 8 * 60 * 60 * 1000L) {
                    sessions.remove(pair[1]);
                    return null;
                }
                return found;
            }
        }
        return null;
    }

    private Session newGuestSession() {
        return newSession(0, false, "");
    }

    private Session newSession(long userId, boolean admin, String email) {
        String token = randomToken(32);
        Session session = new Session(token, randomToken(24), userId, admin, email, System.currentTimeMillis());
        sessions.put(token, session);
        return session;
    }

    private static void setCookie(HttpExchange exchange, String token) {
        String secure = Boolean.parseBoolean(System.getenv().getOrDefault("RECRUITMENT_COOKIE_SECURE", "false"))
                ? "; Secure" : "";
        exchange.getResponseHeaders().add("Set-Cookie",
                "recruit_session=" + token + "; Path=/; HttpOnly; SameSite=Strict" + secure);
    }

    private static void requireCandidate(Session session) throws Forbidden {
        if (session == null || session.userId() <= 0 || session.admin()) throw new Forbidden("Sign in with a candidate profile first.");
    }

    private static void requireAdmin(Session session) throws Forbidden {
        if (session == null || !session.admin()) throw new Forbidden("Admissions administrators only.");
    }

    private static Map<String, String> formData(HttpExchange exchange) throws IOException, BadRequest {
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType == null || !contentType.startsWith("application/x-www-form-urlencoded")) {
            throw new BadRequest("Submit the form using the recruitment site.");
        }
        byte[] bytes = exchange.getRequestBody().readNBytes(64 * 1024 + 1);
        if (bytes.length > 64 * 1024) throw new BadRequest("Form submission is too large.");
        Map<String, String> fields = new HashMap<>();
        for (String pair : new String(bytes, UTF_8).split("&")) {
            if (pair.isEmpty()) continue;
            String[] keyValue = pair.split("=", 2);
            fields.put(decode(keyValue[0]), keyValue.length == 2 ? decode(keyValue[1]) : "");
        }
        return fields;
    }

    private static String query(HttpExchange exchange, String key) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null) return null;
        for (String part : query.split("&")) {
            String[] keyValue = part.split("=", 2);
            if (decode(keyValue[0]).equals(key)) return keyValue.length == 2 ? decode(keyValue[1]) : "";
        }
        return null;
    }

    private static String decode(String value) {
        return URLDecoder.decode(value, UTF_8);
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        respond(exchange, status, body, "text/html; charset=utf-8");
    }

    private static void respond(HttpExchange exchange, int status, String body, String contentType) throws IOException {
        byte[] bytes = body.getBytes(UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.getResponseHeaders().set("X-Frame-Options", "DENY");
        exchange.getResponseHeaders().set("Referrer-Policy", "no-referrer");
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("Content-Security-Policy",
                "default-src 'self'; style-src 'unsafe-inline'; script-src 'self'; frame-ancestors 'none'; form-action 'self'");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static void redirect(HttpExchange exchange, String location) throws IOException {
        exchange.getResponseHeaders().set("Location", location);
        exchange.sendResponseHeaders(303, -1);
    }

    private static String required(Map<String, String> form, String key, String label) throws BadRequest {
        String value = form.getOrDefault(key, "").trim();
        if (value.isEmpty()) throw new BadRequest(label + " is required.");
        return value;
    }

    private static long parseLong(String value, String label) throws BadRequest {
        try {
            long parsed = Long.parseLong(value);
            if (parsed <= 0) throw new NumberFormatException();
            return parsed;
        } catch (NumberFormatException e) {
            throw new BadRequest("Invalid " + label + ".");
        }
    }

    private static long optionalLong(String value) throws BadRequest {
        if (value == null || value.isBlank()) return 0;
        return parseLong(value, "rule id");
    }

    private static double nonNegative(String value, String label) throws BadRequest {
        try {
            double parsed = Double.parseDouble(value);
            if (!Double.isFinite(parsed) || parsed < 0) throw new NumberFormatException();
            return parsed;
        } catch (NumberFormatException e) {
            throw new BadRequest(label + " must be a non-negative number.");
        }
    }

    private static String normalizeEmail(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    static boolean validEmail(String email) {
        if (email.length() > 254) return false;
        int at = email.indexOf('@');
        if (at < 1 || at > 64 || at != email.lastIndexOf('@') || at == email.length() - 1) return false;
        String local = email.substring(0, at);
        if (local.startsWith(".") || local.endsWith(".") || local.contains("..")
                || !local.matches("[A-Za-z0-9._%+-]+")) return false;
        String domain = email.substring(at + 1);
        if (domain.length() > 253 || !domain.contains(".")) return false;
        for (String label : domain.split("\\.", -1)) {
            if (label.isEmpty() || label.length() > 63
                    || !label.matches("[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?")) return false;
        }
        return true;
    }

    private static boolean validPersonName(String value) {
        return value.length() <= 80 && value.matches("[\\p{L}\\p{M}][\\p{L}\\p{M} .'-]*");
    }

    private static void validatePassword(String password) throws BadRequest {
        if (password.length() < 12 || password.length() > 100
                || password.contains("\t") || password.contains("\r") || password.contains("\n")) {
            throw new BadRequest("Password must be 12-100 characters and cannot contain line breaks.");
        }
    }

    static String hash(String password) throws GeneralSecurityException {
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        byte[] derived = derive(password, salt);
        Base64.Encoder encoder = Base64.getEncoder();
        return encoder.encodeToString(salt) + ":" + encoder.encodeToString(derived);
    }

    static boolean check(String password, String encoded) throws GeneralSecurityException {
        String[] parts = encoded.split(":", 2);
        if (parts.length != 2) return false;
        byte[] salt;
        byte[] expected;
        try {
            salt = Base64.getDecoder().decode(parts[0]);
            expected = Base64.getDecoder().decode(parts[1]);
        } catch (IllegalArgumentException e) {
            return false;
        }
        return MessageDigest.isEqual(derive(password, salt), expected);
    }

    private static byte[] derive(String password, byte[] salt) throws GeneralSecurityException {
        var spec = new PBEKeySpec(password.toCharArray(), salt, 120_000, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } finally {
            spec.clearPassword();
        }
    }

    private static String temporaryPassword() {
        final String alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789!@#$%";
        StringBuilder password = new StringBuilder(24);
        for (int i = 0; i < 24; i++) password.append(alphabet.charAt(RANDOM.nextInt(alphabet.length())));
        return password.toString();
    }

    static String universityEmail(String fullName) {
        String normalized = Normalizer.normalize(fullName, Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "").toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", ".").replaceAll("^\\.|\\.$", "");
        if (normalized.isBlank()) normalized = "student";
        String[] parts = normalized.split("\\.");
        String local = parts.length == 1 ? parts[0] : parts[0] + "." + parts[parts.length - 1];
        if (local.length() > 220) local = local.substring(0, 220);
        return local + "@universitat.io";
    }

    private static boolean constantEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(UTF_8), b.getBytes(UTF_8));
    }

    private static boolean isDuplicate(SQLException e) {
        return e.getErrorCode() == 1062;
    }

    private static String fmt(double value) {
        return String.format(Locale.ROOT, "%.2f", value);
    }

    private static String capitalize(String value) {
        return value.isEmpty() ? value : value.substring(0, 1).toUpperCase(Locale.ROOT) + value.substring(1);
    }

    private static String html(String value) {
        if (value == null) return "";
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private static String randomToken(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static final class BadRequest extends Exception {
        BadRequest(String message) { super(message); }
    }

    private static final class Forbidden extends Exception {
        Forbidden(String message) { super(message); }
    }

    static final class Database {
        private final String url;
        private final String user;
        private final String password;

        Database(String url, String user, String password) {
            this.url = url;
            this.user = user;
            this.password = password;
        }

        Connection connect() throws SQLException {
            return DriverManager.getConnection(url, user, password);
        }

        void initialize() throws SQLException {
            try (Connection c = connect(); var st = c.createStatement()) {
                st.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS recruitment_admins(
                          id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
                          email VARCHAR(254) NOT NULL UNIQUE,
                          password_hash VARCHAR(255) NOT NULL,
                          created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                        """);
                st.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS candidates(
                          id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
                          first_name VARCHAR(80) NOT NULL,
                          last_name VARCHAR(80) NOT NULL,
                          email VARCHAR(254) NOT NULL UNIQUE,
                          password_hash VARCHAR(255) NOT NULL,
                          created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                        """);
                st.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS faculties(
                          id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
                          name VARCHAR(120) NOT NULL UNIQUE,
                          minimum_points DECIMAL(8,2) NOT NULL DEFAULT 0,
                          reserve_floor DECIMAL(8,2) NOT NULL DEFAULT 0,
                          created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                        """);
                st.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS faculty_exam_rules(
                          id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
                          faculty_id BIGINT UNSIGNED NOT NULL,
                          subject VARCHAR(100) NOT NULL,
                          exam_level ENUM('basic','extended','oral') NOT NULL,
                          coefficient DECIMAL(6,2) NOT NULL DEFAULT 0,
                          included BOOLEAN NOT NULL DEFAULT TRUE,
                          required BOOLEAN NOT NULL DEFAULT FALSE,
                          CONSTRAINT uq_faculty_exam_rule UNIQUE(faculty_id,subject,exam_level),
                          CONSTRAINT fk_exam_rule_faculty FOREIGN KEY(faculty_id) REFERENCES faculties(id) ON DELETE CASCADE
                        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                        """);
                st.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS applications(
                          id CHAR(36) NOT NULL PRIMARY KEY,
                          candidate_id BIGINT UNSIGNED NOT NULL,
                          faculty_id BIGINT UNSIGNED NOT NULL,
                          matura_document_id VARCHAR(100) NOT NULL,
                          score_points DECIMAL(10,2) NOT NULL,
                          maximum_points DECIMAL(10,2) NOT NULL,
                          decision ENUM('pending','accepted','declined','reserve') NOT NULL DEFAULT 'pending',
                          enrolled BOOLEAN NOT NULL DEFAULT FALSE,
                          provision_status VARCHAR(30) NOT NULL DEFAULT 'not requested',
                          generated_email VARCHAR(254) NULL,
                          created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                          CONSTRAINT uq_candidate_faculty_application UNIQUE(candidate_id,faculty_id),
                          CONSTRAINT fk_application_candidate FOREIGN KEY(candidate_id) REFERENCES candidates(id) ON DELETE CASCADE,
                          CONSTRAINT fk_application_faculty FOREIGN KEY(faculty_id) REFERENCES faculties(id) ON DELETE RESTRICT,
                          KEY ix_application_decision(decision,faculty_id,score_points)
                        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                        """);
                st.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS application_scores(
                          id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
                          application_id CHAR(36) NOT NULL,
                          subject VARCHAR(100) NOT NULL,
                          exam_level ENUM('basic','extended','oral') NOT NULL,
                          score_percent DECIMAL(5,2) NOT NULL,
                          coefficient_snapshot DECIMAL(6,2) NOT NULL,
                          points DECIMAL(10,2) NOT NULL,
                          CONSTRAINT fk_application_score_application FOREIGN KEY(application_id) REFERENCES applications(id) ON DELETE CASCADE
                        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                        """);
                st.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS enrollment_outbox(
                          id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
                          application_id CHAR(36) NOT NULL UNIQUE,
                          payload JSON NOT NULL,
                          published_at TIMESTAMP NULL,
                          created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
                        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                        """);
                st.executeUpdate("""
                        CREATE TABLE IF NOT EXISTS recruitment_mail_outbox(
                          id BIGINT UNSIGNED NOT NULL AUTO_INCREMENT PRIMARY KEY,
                          application_id CHAR(36) NOT NULL UNIQUE,
                          recipient VARCHAR(254) NOT NULL,
                          encrypted_password VARBINARY(256) NULL,
                          nonce VARBINARY(32) NULL,
                          status ENUM('queued','sent','failed') NOT NULL DEFAULT 'queued',
                          attempts INT UNSIGNED NOT NULL DEFAULT 0,
                          last_error VARCHAR(500) NULL,
                          created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
                          sent_at TIMESTAMP NULL,
                          CONSTRAINT fk_recruit_mail_application FOREIGN KEY(application_id) REFERENCES applications(id) ON DELETE CASCADE
                        ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                        """);
            }
        }

        void ensureAdmin(String email, String password) throws Exception {
            if (email.isBlank() || password.isBlank()) {
                throw new IllegalStateException("Configure RECRUITMENT_ADMIN_EMAIL and RECRUITMENT_ADMIN_PASSWORD before startup.");
            }
            if (password.length() < 16) throw new IllegalStateException("Recruitment admin password must be at least 16 characters.");
            try (Connection c = connect(); var st = c.createStatement();
                 var rs = st.executeQuery("SELECT COUNT(*) FROM recruitment_admins")) {
                rs.next();
                if (rs.getLong(1) > 0) return;
            }
            try (Connection c = connect();
                 var ps = c.prepareStatement("INSERT INTO recruitment_admins(email,password_hash) VALUES(?,?)")) {
                ps.setString(1, normalizeEmail(email));
                ps.setString(2, hash(password));
                ps.executeUpdate();
                System.out.println("Initialized recruitment administrator account " + normalizeEmail(email));
            }
        }

        Faculty faculty(long id) throws SQLException {
            try (Connection c = connect(); var ps = c.prepareStatement(
                    "SELECT id,name,minimum_points,reserve_floor FROM faculties WHERE id=?")) {
                ps.setLong(1, id);
                try (var rs = ps.executeQuery()) {
                    return rs.next() ? new Faculty(rs.getLong(1), rs.getString(2), rs.getDouble(3), rs.getDouble(4)) : null;
                }
            }
        }

        List<Faculty> faculties() throws SQLException {
            List<Faculty> rows = new ArrayList<>();
            try (Connection c = connect(); var ps = c.prepareStatement(
                    "SELECT id,name,minimum_points,reserve_floor FROM faculties ORDER BY name");
                 var rs = ps.executeQuery()) {
                while (rs.next()) rows.add(new Faculty(rs.getLong(1), rs.getString(2), rs.getDouble(3), rs.getDouble(4)));
            }
            return rows;
        }

        List<Rule> rules(long facultyId) throws SQLException {
            List<Rule> rows = new ArrayList<>();
            try (Connection c = connect(); var ps = c.prepareStatement("""
                    SELECT id,subject,exam_level,coefficient,included,required
                    FROM faculty_exam_rules WHERE faculty_id=? ORDER BY subject,exam_level
                    """)) {
                ps.setLong(1, facultyId);
                try (var rs = ps.executeQuery()) {
                    while (rs.next()) {
                        double coefficient = rs.getBoolean(5) ? rs.getDouble(4) : 0;
                        rows.add(new Rule(rs.getLong(1), rs.getString(2), rs.getString(3), coefficient, rs.getBoolean(6)));
                    }
                }
            }
            return rows;
        }

        Candidate candidate(long id) throws SQLException {
            try (Connection c = connect(); var ps = c.prepareStatement(
                    "SELECT id,first_name,last_name,email FROM candidates WHERE id=?")) {
                ps.setLong(1, id);
                try (var rs = ps.executeQuery()) {
                    return rs.next() ? new Candidate(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)) : null;
                }
            }
        }

        List<Candidate> allCandidates() throws SQLException {
            List<Candidate> rows = new ArrayList<>();
            try (Connection c = connect(); var ps = c.prepareStatement(
                    "SELECT id,first_name,last_name,email FROM candidates ORDER BY created_at DESC");
                 var rs = ps.executeQuery()) {
                while (rs.next()) rows.add(new Candidate(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)));
            }
            return rows;
        }

        List<Application> applicationsForCandidate(long candidateId) throws SQLException {
            return applications("""
                    WHERE c.id=?
                    ORDER BY a.created_at DESC
                    """, candidateId);
        }

        List<Application> allApplications() throws SQLException {
            return applications("ORDER BY f.name,c.last_name,c.first_name,a.score_points DESC", null);
        }

        String examBreakdown(String applicationId) throws SQLException {
            StringBuilder html = new StringBuilder("<ul>");
            try (Connection c = connect(); var ps = c.prepareStatement("""
                    SELECT subject,exam_level,score_percent,coefficient_snapshot,points
                    FROM application_scores WHERE application_id=? ORDER BY subject,exam_level
                    """)) {
                ps.setString(1, applicationId);
                try (var rs = ps.executeQuery()) {
                    while (rs.next()) {
                        html.append("<li>").append(RecruitmentService.html(rs.getString(1))).append(" (")
                                .append(RecruitmentService.html(rs.getString(2))).append("): ")
                                .append(RecruitmentService.fmt(rs.getDouble(3))).append("% × ")
                                .append(RecruitmentService.fmt(rs.getDouble(4))).append(" = ")
                                .append(RecruitmentService.fmt(rs.getDouble(5))).append("</li>");
                    }
                }
            }
            return html.append("</ul>").toString();
        }

        private List<Application> applications(String suffix, Long candidateId) throws SQLException {
            List<Application> rows = new ArrayList<>();
            String sql = """
                    SELECT a.id,c.first_name,c.last_name,c.email,f.name,a.matura_document_id,
                           a.score_points,a.maximum_points,f.minimum_points,f.reserve_floor,a.decision,
                           a.enrolled,a.provision_status,COALESCE(a.generated_email,''),COALESCE(m.status,'not queued')
                    FROM applications a
                    JOIN candidates c ON c.id=a.candidate_id
                    JOIN faculties f ON f.id=a.faculty_id
                    LEFT JOIN recruitment_mail_outbox m ON m.application_id=a.id
                    """ + suffix;
            try (Connection c = connect(); var ps = c.prepareStatement(sql)) {
                if (candidateId != null) ps.setLong(1, candidateId);
                try (var rs = ps.executeQuery()) {
                    while (rs.next()) rows.add(new Application(
                            rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),
                            rs.getString(6),rs.getDouble(7),rs.getDouble(8),rs.getDouble(9),rs.getDouble(10),
                            rs.getString(11),rs.getBoolean(12),rs.getString(13),rs.getString(14),rs.getString(15)));
                }
            }
            return rows;
        }
    }

    static byte[][] encrypt(byte[] keyBytes, String text) throws Exception {
        var key = new javax.crypto.spec.SecretKeySpec(keyBytes, "AES");
        var cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        byte[] nonce = new byte[12];
        RANDOM.nextBytes(nonce);
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, key, new javax.crypto.spec.GCMParameterSpec(128, nonce));
        return new byte[][]{cipher.doFinal(text.getBytes(UTF_8)), nonce};
    }

    static String decrypt(byte[] keyBytes, byte[] encrypted, byte[] nonce) throws Exception {
        var key = new javax.crypto.spec.SecretKeySpec(keyBytes, "AES");
        var cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(javax.crypto.Cipher.DECRYPT_MODE, key, new javax.crypto.spec.GCMParameterSpec(128, nonce));
        return new String(cipher.doFinal(encrypted), UTF_8);
    }
}
