# Room Reservation

University room timetable and reservation system.

## Architecture Overview

The JavaFX desktop client opens on a campus start view with notices, timetable updates, upcoming events, and links to the services. The client keeps its tab-separated TCP protocol; a routing gateway forwards it to the timetable service. The timetable service owns the timetable database, stores campus notices/events, and publishes committed booking events through a transactional outbox to Kafka. A notification worker consumes those events and stores them in its own database. The separate recruitment website owns candidate applications and faculty scoring rules; accepted applicants are provisioned as timetable student accounts through Kafka.

### Components

| Component | Purpose | Container/host port |
|---|---|---|
| JavaFX client | Desktop timetable UI | Host application; connects to `localhost:5555` |
| API/routing gateway | Legacy TCP forwarding and HTTP routing | `5555` TCP, `8080` HTTP |
| Timetable service | Current room, class, teacher, user, and booking logic | Internal TCP `5556`, HTTP `8081` |
| MySQL | Timetable data | Internal only, `db:3306` |
| Kafka | KRaft event broker (single-node development setup) | Internal only, `kafka:9092` |
| Notification service | Idempotently records booking events for future notification delivery | Internal worker |
| Notification MySQL | Notification event/delivery data | Internal only |
| Recruitment website | Candidate profiles, applications, faculty matura rules, admin decisions and enrollment | `8082` HTTP |
| Recruitment MySQL | Candidate profile and application data | Internal only |
| Campus notices/events | Admin-published public notices and future campus events, plus timetable updates | Timetable MySQL |
| Server Panel | Starts/stops the Compose stack and follows container logs | Host JavaFX application |

### API & Status

The desktop client still uses the legacy TCP protocol through the gateway. New integrations can use the gateway's HTTP routes:

- `GET http://localhost:8080/health`
- `GET http://localhost:8080/api/v1/rooms`
- `GET http://localhost:8080/api/v1/classes`
- `GET http://localhost:8080/api/v1/teachers`
- `GET http://localhost:8080/api/v1/bookings?from=2026-12-14&to=2026-12-18`
- Recruitment website: `http://localhost:8082`
- Campus notices and events are published by timetable admins in **Configure > Campus updates**.
- The timetable service creates the `campus_updates` table automatically on startup, including for existing database volumes; no manual SQL reset is needed.
- The **School register** navigation item is a placeholder for a future grades and attendance service.

> **Current limitations:**
> - The HTTP API is read-only. Booking writes still use the existing client protocol.
> - No email provider is configured yet; the notification worker only persists received events.

### Demo & Admin Accounts

- **Demo teacher:** `jan.kowalski` with password `haslo1` (included in the fresh database seed).
- **Admin account:** Created automatically on first startup when no admin exists. On the first startup with this update, an existing admin password is rotated once if `TIMETABLE_ADMIN_PASSWORD` is not configured. The Server Panel saves the generated password in the project's `.env` file and displays it whenever the panel opens. The timetable container is recreated once so it uses this saved value; future server starts synchronize the admin password from `TIMETABLE_ADMIN_PASSWORD`. This value is stored as plain text in `.env`; keep that file private and uncommitted.
- New accounts choose **Student** or **Teacher** when registering. Existing legacy `user` accounts are migrated to **student**; admins can change roles in Configure. Both roles keep the current regular-user permissions.

---

## Requirements

- **Docker Desktop** with Docker Compose.
- **JDK 21** and **Maven** for local builds or Windows app images.
- **WiX Toolset 3.x** for Windows installer builds.

---

## Run the Container Stack

### 1. Configure and Start

From PowerShell in the project directory, copy `.env.example` to `.env` only if you do not already have a `.env`. Fill in the database passwords, recruitment administrator credentials, and a generated encryption key before starting the stack. Preserve any existing `.env`; it contains local secrets and should never be committed or shared.

```powershell
if (-not (Test-Path .env)) { Copy-Item .env.example .env } # Preserve any existing secrets
notepad .env                                 # Set all required values; never share or commit this file
docker compose config --quiet                # Validate Compose configuration without starting containers
docker compose up -d --build                 # Build and start the full service stack and recruitment site
docker compose ps                            # Show container states
docker compose logs -f                      # Follow logs from all services
docker compose down --remove-orphans         # Stop containers without deleting persistent database data
```

### Recruitment workflow

- Candidates create a **recruitment-only** profile using their personal email, then submit their name, surname, matura document ID, faculty, and results. This does not create a timetable account. No document file or PESEL is collected.
- Admissions admins sign in using `RECRUITMENT_ADMIN_EMAIL` and `RECRUITMENT_ADMIN_PASSWORD`. The first admin is initialized on the recruitment database's first start; changing these environment values later does not reset an existing admin password.
- Admins create faculties and configure each subject's exam level, coefficient, inclusion, and required/optional status. The site calculates `percentage × coefficient`, sums included subjects, and displays the total. The faculty's maximum is derived from its configured coefficients.
- Minimum points and reserve-list floor are comparison hints only. The site never automatically accepts, declines, or reserve-lists an applicant; an admin chooses each decision.
- Admins may delete one application, one candidate profile and their applications, or all candidate profiles and applications. Deletion is blocked while enrollment provisioning is in progress. Deleting a candidate profile does not revoke a timetable account that has already been provisioned.
- When an admin enrolls an accepted candidate, Kafka provisions a unique `name.surname@universitat.io` timetable username (adding a number on collisions), with a temporary password and mandatory password change at first login. The recruitment service emails the credentials to the candidate's personal email.

### Gmail delivery configuration

Set `GMAIL_USERNAME`, `GMAIL_APP_PASSWORD`, and `MAIL_FROM` in `.env` to the Gmail account, Google **App Password**, and sender address. `GMAIL_SMTP_HOST` and `GMAIL_SMTP_PORT` default to `smtp.gmail.com:587`. Do not use a normal Google account password. Without SMTP configuration, generated credential emails remain queued; failed emails can be retried from the admin page.

Generate and preserve `RECRUITMENT_CREDENTIAL_ENCRYPTION_KEY` in `.env` as base64 of 32 random bytes (the PowerShell command is included in `.env.example`). It encrypts temporary passwords in the queued-mail database. Keep this key backed up and stable; losing it makes queued credentials unrecoverable. Mail configuration changes require recreating the service:

```powershell
docker compose up -d --force-recreate recruitment-service
```

The generated `@universitat.io` address is the student's application/timetable login name; this service does **not** create an external Gmail/Google Workspace mailbox. The site is plain HTTP for local development; deploy it behind HTTPS before exposing real applicant data publicly, and set `RECRUITMENT_COOKIE_SECURE=true` in `.env` when HTTPS is enabled.

### Windows desktop apps

Run `build-exe.bat` from the project folder to create two setup installers in `dist\`:

- `univereservat.server-1.5.exe` installs the Server Panel. The backend runs in Docker Compose.
- `univereservat.io-1.5.exe` installs the desktop client.

These `.exe` files are installers, not the apps themselves. Run each installer once and wait for setup to finish; then open **Rooms > univereservat.server** or **Rooms > univereservat.io** from the Start menu. Re-running an already installed same-version installer can be rejected by Windows Installer. New versions use the upgrade IDs in `build-exe.bat` to upgrade the existing installation.

Start Docker Desktop before opening the Server Panel. Select the folder containing `docker-compose.yml` if it is not already selected, then use **Start / Build** to launch the stack. The first generated admin password is stored as `TIMETABLE_ADMIN_PASSWORD` in that folder's `.env`, allowing it to be displayed after later panel launches and used consistently by the server. Click a source in the log table, or use the source selector, to filter the displayed logs; incoming logs continue to be collected while filtered. Existing database roles are migrated by the service at startup; do not rerun `schema.sql` on a populated database.

Requirements for building: JDK 21, Maven, and WiX Toolset 3.x on `PATH`. To build portable app images instead of installers, run:

```powershell
.\build-exe.bat appimage
```

The script recreates the generated `build-in\` and `dist\` folders. If the older `RoomsServerPanel` app was installed separately, uninstall it once from Windows **Settings > Apps**; the new server installer replaces the old console-server package.