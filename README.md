# Room Reservation

A Java room-reservation and timetable application for a university. It has a JavaFX desktop client and a TCP server that reads and writes reservations in MySQL. The timetable supports month, week, and day views; bookings can be grouped. Admins can create and cancel bookings and configure rooms, classes, and teachers.

## Architecture

- **Client:** JavaFX desktop application. By default, it connects to `localhost:5555`.
- **Server:** Java TCP service listening on port `5555`.
- **Database:** MySQL 8.4. With Docker Compose, the server connects to the `db` service at `db:3306`, using database `uni_rooms`.
- **Schema and sample data:** [`schema.sql`](schema.sql).

The database port is not published to Windows by default. The desktop client connects to the server, not directly to MySQL.

## Requirements

For the Docker setup:

- Docker Desktop with Docker Compose.

For local development or Windows app-image builds:

- JDK 21 (includes `jpackage`).
- Maven.

## Docker: build and run

Run these commands in PowerShell from the project directory.

Create a `.env` file in the project root with strong, private passwords:

```dotenv
DB_ROOT_PASS= (root password)
DB_PASS= (user password)
```


```powershell
docker compose config --quiet          # Validate the Compose configuration
docker compose up -d --build           # Build the server image and start MySQL and the server
docker compose ps                      # Check container status
docker compose logs -f server          # Follow server logs; Ctrl+C stops following
docker compose logs -f db              # Follow MySQL logs
docker compose restart server          # Restart only the application server
docker compose stop                    # Stop containers without removing them
docker compose start                   # Start stopped containers again
docker compose down                    # Remove containers and network; keep database data
```

The server publishes port `5555` on the host. The MySQL port is only available to containers on the Compose network.

### Admin account

When the server starts with no admin row, it creates an `admin` account and prints a random password once:

```powershell
docker compose logs server | Select-String "Created admin account" # Find the login and password in the logs
```

### Connect to MySQL

```powershell
docker compose exec db mysql -urooms -p uni_rooms # Open a MySQL prompt as the application user
```

At the MySQL prompt, for example:

```sql
SHOW TABLES;
SELECT username, role FROM users;
```

Use `-uroot -p` instead of `-urooms -p` when root privileges are needed; enter `DB_ROOT_PASS` when prompted.

### Database initialization and reset

Compose mounts `schema.sql` as a MySQL initialization script. MySQL runs it only when the database volume is first created. It is not automatically reapplied when the file changes.

The schema contains `DROP TABLE` statements. To apply structural changes to an existing database, create and run a deliberate migration; do not rerun the full schema against data you want to keep.

```powershell
docker compose down -v                   # Destructive: remove the database volume and all its data
docker compose up -d --build             # Recreate an empty database and initialize it from schema.sql
```

## Run and build locally

The server's local defaults are `jdbc:mysql://localhost:3306/uni_rooms`, user `root`, and an empty password. A local server therefore needs a MySQL instance reachable on Windows at port `3306`; the Compose MySQL port is not published.

```powershell
mvn test                                  # Compile and run tests
mvn clean package                         # Build the runnable server and client JARs
mvn compile exec:java                     # Run the server using its configured DB_URL/DB_USER/DB_PASS
mvn javafx:run                             # Run the JavaFX client; it connects to localhost:5555 by default
```

To configure the local server connection before launching it:

```powershell
$env:DB_URL = "jdbc:mysql://localhost:3306/uni_rooms"
$env:DB_USER = "root"
$env:DB_PASS = "your_mysql_password"
mvn compile exec:java                     # Start the server with these database settings
```

The server and Docker server both use port `5555`; do not run both at once on the same host.

## Build Windows executables

Run on Windows with JDK 21 and Maven:

```powershell
.\build-exe.bat                            # Build app images in dist\RoomsServer and dist\RoomsClient
.\build-exe.bat installer                  # Build Windows installers; requires WiX Toolset 3.x
```

Each app image must remain together with its `runtime` directory. The client defaults to `localhost:5555`, which works with the Docker server on the same computer.

To connect a client to a server on another computer:

```powershell
$env:ROOMS_HOST = "192.168.1.50"          # Replace with the server computer's address
$env:ROOMS_PORT = "5555"
.\dist\RoomsClient\RoomsClient.exe
```

Allow inbound TCP port `5555` through the server computer's firewall if remote clients need access.

The standalone Windows server app image needs its own reachable MySQL configuration via `DB_URL`, `DB_USER`, and `DB_PASS`. It does not use the Docker service name `db`.
