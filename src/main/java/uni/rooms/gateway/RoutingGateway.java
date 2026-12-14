package uni.rooms.gateway;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.net.ServerSocket;
import java.net.Socket;

public final class RoutingGateway {
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();
    private static final String TIMETABLE_HTTP = System.getenv()
            .getOrDefault("TIMETABLE_HTTP_URL", "http://timetable-service:8081");
    private static final String TIMETABLE_TCP_HOST = System.getenv()
            .getOrDefault("TIMETABLE_TCP_HOST", "timetable-service");
    private static final int TIMETABLE_TCP_PORT = Integer.parseInt(System.getenv()
            .getOrDefault("TIMETABLE_TCP_PORT", "5556"));

    private RoutingGateway() {}

    public static void main(String[] args) throws Exception {
        int httpPort = Integer.parseInt(System.getenv().getOrDefault("GATEWAY_HTTP_PORT", "8080"));
        int tcpPort = Integer.parseInt(System.getenv().getOrDefault("GATEWAY_TCP_PORT", "5555"));
        startHttp(httpPort);
        startTcp(tcpPort);
    }

    private static void startHttp(int port) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", RoutingGateway::proxyHttp);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        System.out.println("Gateway HTTP listener on " + port);
    }

    private static void proxyHttp(HttpExchange exchange) throws IOException {
        String requestId = UUID.randomUUID().toString();
        String path = exchange.getRequestURI().toString();
        System.out.println("requestId=" + requestId + " route=" + exchange.getRequestMethod() + " " + path
                + " target=timetable-service");
        try {
            URI target = URI.create(TIMETABLE_HTTP + path);
            byte[] requestBody = exchange.getRequestBody().readAllBytes();
            HttpRequest.Builder request = HttpRequest.newBuilder(target)
                    .timeout(Duration.ofSeconds(30))
                    .method(exchange.getRequestMethod(), requestBody.length == 0
                            ? HttpRequest.BodyPublishers.noBody()
                            : HttpRequest.BodyPublishers.ofByteArray(requestBody));
            String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
            if (contentType != null) request.header("Content-Type", contentType);
            HttpResponse<byte[]> response = HTTP_CLIENT
                    .send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
            String responseType = response.headers().firstValue("Content-Type").orElse("application/json");
            exchange.getResponseHeaders().set("Content-Type", responseType);
            exchange.getResponseHeaders().set("X-Request-Id", requestId);
            byte[] responseBody = response.body();
            exchange.sendResponseHeaders(response.statusCode(), responseBody.length);
            exchange.getResponseBody().write(responseBody);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            sendError(exchange, requestId, 502, "Gateway interrupted");
        } catch (Exception e) {
            System.err.println("requestId=" + requestId + " target=timetable-service error=" + e.getMessage());
            sendError(exchange, requestId, 502, "Timetable service unavailable");
        } finally {
            exchange.close();
        }
    }

    private static void sendError(HttpExchange exchange, String requestId, int status, String message)
            throws IOException {
        byte[] body = ("{\"error\":\"" + message + "\",\"requestId\":\"" + requestId + "\"}")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.getResponseHeaders().set("X-Request-Id", requestId);
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
    }

    private static void startTcp(int port) throws IOException {
        var executor = Executors.newCachedThreadPool();
        try (var listener = new ServerSocket(port)) {
            System.out.println("Gateway legacy TCP listener on " + port
                    + " -> " + TIMETABLE_TCP_HOST + ":" + TIMETABLE_TCP_PORT);
            while (true) {
                Socket client = listener.accept();
                executor.execute(() -> proxyTcp(client, executor));
            }
        }
    }

    private static void proxyTcp(Socket client, java.util.concurrent.ExecutorService executor) {
        String peer = String.valueOf(client.getRemoteSocketAddress());
        try (client; var service = new Socket(TIMETABLE_TCP_HOST, TIMETABLE_TCP_PORT)) {
            System.out.println("legacy client connected peer=" + peer + " route=timetable-service");
            var finished = new CountDownLatch(2);
            executor.execute(() -> copy(client, service, finished));
            copy(service, client, finished);
            finished.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            System.err.println("legacy route failed peer=" + peer + " error=" + e.getMessage());
        }
    }

    private static void copy(Socket source, Socket destination, CountDownLatch finished) {
        try {
            source.getInputStream().transferTo(destination.getOutputStream());
            destination.shutdownOutput();
        } catch (IOException e) {
            if (!source.isClosed() && !destination.isClosed()) {
                System.err.println("legacy stream ended with an I/O error: " + e.getMessage());
            }
        } finally {
            finished.countDown();
        }
    }
}
