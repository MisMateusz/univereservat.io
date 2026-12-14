# Room Reservation

University room timetable and reservation system.

## Architecture Overview

The JavaFX desktop client keeps its existing tab-separated TCP protocol during migration; a routing gateway forwards it to the timetable service. The gateway also exposes HTTP/JSON read endpoints. The timetable service owns the reservation database and publishes committed booking events through a transactional outbox to Kafka. A notification worker consumes those events and stores them in its own database.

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
| Server Panel | Starts/stops the Compose stack and follows container logs | Host JavaFX application |

### API & Status

The desktop client still uses the legacy TCP protocol through the gateway. New integrations can use the gateway's HTTP routes:

- `GET http://localhost:8080/health`
- `GET http://localhost:8080/api/v1/rooms`
- `GET http://localhost:8080/api/v1/classes`
- `GET http://localhost:8080/api/v1/teachers`
- `GET http://localhost:8080/api/v1/bookings?from=2026-12-14&to=2026-12-18`

> **Current limitations:**
> - The HTTP API is read-only. Booking writes still use the existing client protocol.
> - No email provider is configured yet; the notification worker only persists received events.

### Demo & Admin Accounts

- **Demo teacher:** `jan.kowalski` with password `haslo1` (included in the fresh database seed).
- **Admin account:** Created automatically on first startup when no admin exists; its generated password is shown in the Server Panel's pinned credentials section at creation time. Existing password hashes cannot be reversed to recover a password.
- New accounts choose **Student** or **Teacher** when registering. Existing legacy `user` accounts are migrated to **student**; admins can change roles in Configure. Both roles keep the current regular-user permissions.

---

## Requirements

- **Docker Desktop** with Docker Compose.
- **JDK 21** and **Maven** for local builds or Windows app images.
- **WiX Toolset 3.x** for Windows installer builds.

---

## Run the Container Stack

### 1. Configure and Start

From PowerShell in the project directory, create `.env` from the example, set private passwords, and start the stack:

```powershell
Copy-Item .env.example .env                 # Create local environment configuration
notepad .env                                 # Set DB_ROOT_PASS and DB_PASS; do not share or commit this file
docker compose config --quiet                # Validate Compose configuration without starting containers
docker compose up -d --build                 # Build and start MySQL, Kafka, timetable, gateway, and notification services
docker compose ps                            # Show container states
docker compose logs -f                      # Follow logs from all services
docker compose down --remove-orphans         # Stop containers without deleting persistent database data
```

### Windows desktop apps

Run `build-exe.bat` from the project folder to create two setup installers in `dist\`:

- `univereservat.server-1.2.exe` installs the Server Panel. The backend runs in Docker Compose.
- `univereservat.io-1.2.exe` installs the desktop client.

These `.exe` files are installers, not the apps themselves. Run each installer once and wait for setup to finish; then open **Rooms > univereservat.server** or **Rooms > univereservat.io** from the Start menu. Re-running an already installed same-version installer can be rejected by Windows Installer. New versions use the upgrade IDs in `build-exe.bat` to upgrade the existing installation.

Start Docker Desktop before opening the Server Panel. Select the folder containing `docker-compose.yml` if it is not already selected, then use **Start / Build** to launch the stack. Click a source in the log table, or use the source selector, to filter the displayed logs; incoming logs continue to be collected while filtered. Existing database roles are migrated by the service at startup; do not rerun `schema.sql` on a populated database.

Requirements for building: JDK 21, Maven, and WiX Toolset 3.x on `PATH`. To build portable app images instead of installers, run:

```powershell
.\build-exe.bat appimage
```

The script recreates the generated `build-in\` and `dist\` folders. If the older `RoomsServerPanel` app was installed separately, uninstall it once from Windows **Settings > Apps**; the new server installer replaces the old console-server package.