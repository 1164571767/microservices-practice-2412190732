package com.zjgsu.sfy.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class GatewayAuthorizationTest {
  private static final String OWNER_ID = "9a1d31d1-6107-4003-9fc6-42a8265e24e8";
  private static final String ADMIN_ID = "7c191037-6bb3-475d-ad25-ac441cb697e1";
  private static final String EMPLOYEES = "/api/identity/employees";
  private static final AtomicReference<Forwarded> FORWARDED = new AtomicReference<>();
  private static final HttpServer IDENTITY = startServer(true);
  private static final HttpServer PATIENT = startServer(false);

  private final HttpClient client = HttpClient.newBuilder()
      .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(3)).build();

  @LocalServerPort private int port;

  @DynamicPropertySource
  static void routes(DynamicPropertyRegistry properties) {
    properties.add("gateway.identity-url", () -> origin(IDENTITY));
    route(properties, 0, "identity", IDENTITY);
    route(properties, 1, "auth", IDENTITY);
    route(properties, 2, "owner", PATIENT);
  }

  private static void route(DynamicPropertyRegistry properties, int index, String name, HttpServer server) {
    String prefix = "spring.cloud.gateway.server.webflux.routes[" + index + "].";
    properties.add(prefix + "id", () -> name);
    properties.add(prefix + "uri", () -> origin(server));
    properties.add(prefix + "predicates[0]", () -> "Path=/api/" + name + "/**");
  }

  @BeforeEach
  void clearUpstream() {
    FORWARDED.set(null);
  }

  @AfterAll
  static void stopUpstreams() {
    IDENTITY.stop(0);
    PATIENT.stop(0);
  }

  @ParameterizedTest(name = "{0} {1} token={2} returns {3}")
  @CsvSource({
      "GET, /api/identity/employees, none, 401, AUTH_UNAUTHENTICATED",
      "GET, /api/identity/employees, invalid, 401, AUTH_UNAUTHENTICATED",
      "GET, /api/identity/employees, owner, 403, AUTH_FORBIDDEN",
      "POST, /api/identity/employees/id/password-reset, owner, 403, AUTH_FORBIDDEN",
      "POST, /api/identity/users, owner, 403, AUTH_FORBIDDEN",
      "GET, /api/identity/employees, offline, 503, DEPENDENCY_UNAVAILABLE",
      "GET, /api/identity/employees, malformed-profile, 503, DEPENDENCY_UNAVAILABLE",
      "GET, /api/auth/login, none, 401, AUTH_UNAUTHENTICATED",
      "GET, /api/identity/employees//, owner, 400, INVALID_PATH",
      "GET, /internal/identity, admin, 404, none",
      "GET, /api/ownership, owner, 404, none"
  })
  void rejectsBeforeForwarding(String method, String path, String token, int status, String error)
      throws Exception {
    var response = request(method, path, token);
    assertThat(response.statusCode()).isEqualTo(status);
    if (!error.equals("none")) {
      assertThat(response.body()).contains("\"code\":\"" + error + "\"");
    }
    assertThat(FORWARDED.get()).isNull();
  }

  @Test
  void verifiedIdentityHeadersReachPatientService() throws Exception {
    var response = request("PUT", "/api/owner/pets/abc?size=1", "owner");
    assertThat(response.statusCode()).isEqualTo(201);
    assertThat(FORWARDED.get())
        .isEqualTo(new Forwarded("PUT", "/api/owner/pets/abc?size=1", "{}",
            "Bearer owner", OWNER_ID, "OWNER"));
  }

  @Test
  void administratorReachesEmployeeEndpoint() throws Exception {
    assertThat(request("GET", EMPLOYEES, "admin").statusCode()).isEqualTo(201);
    assertThat(FORWARDED.get())
        .isEqualTo(new Forwarded("GET", EMPLOYEES, "", "Bearer admin", ADMIN_ID, "ADMIN"));
  }

  @Test
  void publicLoginDropsAuthorizationAndIdentityHeaders() throws Exception {
    assertThat(request("POST", "/api/auth/login", "stale").statusCode()).isEqualTo(201);
    assertThat(FORWARDED.get())
        .isEqualTo(new Forwarded("POST", "/api/auth/login", "{}", null, null, null));
  }

  @Test
  void healthIsPublic() throws Exception {
    var response = request("GET", "/api/health", "none");
    assertThat(response.statusCode()).isEqualTo(200);
    assertThat(response.body()).isEqualTo("{\"status\":\"UP\"}");
    assertThat(FORWARDED.get()).isNull();
  }

  private HttpResponse<String> request(String method, String path, String token) throws Exception {
    var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
        .timeout(Duration.ofSeconds(10))
        .header("X-User-Id", "forged-id")
        .header("X-User-Roles", "ADMIN")
        .header("X-Auth-Role", "ADMIN")
        .header("X_Service_Token", "untrusted")
        .header("X-Forwarded-User", "untrusted")
        .method(method, method.equals("GET") ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString("{}"));
    if (!token.equals("none")) {
      request.header("Authorization", "Bearer " + token);
    }
    return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
  }

  private static HttpServer startServer(boolean isIdentity) {
    try {
      var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      server.createContext("/", exchange -> {
        try (exchange) {
          if (isIdentity && exchange.getRequestURI().getPath().equals("/api/identity/me")) {
            verifyToken(exchange);
          } else {
            var headers = exchange.getRequestHeaders();
            if (headers.containsKey("X-Auth-Role") || headers.containsKey("X_Service_Token")
                || headers.containsKey("X-Forwarded-User")) {
              exchange.sendResponseHeaders(400, -1);
              return;
            }
            FORWARDED.set(new Forwarded(exchange.getRequestMethod(),
                exchange.getRequestURI().toString(),
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8),
                headers.getFirst("Authorization"), headers.getFirst("X-User-Id"),
                headers.getFirst("X-User-Roles")));
            exchange.sendResponseHeaders(201, -1);
          }
        }
      });
      server.start();
      return server;
    } catch (IOException exception) {
      throw new IllegalStateException("Could not start test upstream", exception);
    }
  }

  private static void verifyToken(HttpExchange exchange) throws IOException {
    String token = exchange.getRequestHeaders().getFirst("Authorization");
    switch (token == null ? "" : token) {
      case "Bearer owner" -> profile(exchange, OWNER_ID, "OWNER");
      case "Bearer admin" -> profile(exchange, ADMIN_ID, "ADMIN");
      case "Bearer malformed-profile" -> profile(exchange, "invalid-id", "ADMIN");
      case "Bearer offline" -> exchange.sendResponseHeaders(503, -1);
      default -> exchange.sendResponseHeaders(401, -1);
    }
  }

  private static void profile(HttpExchange exchange, String id, String role) throws IOException {
    byte[] body = ("{\"id\":\"" + id + "\",\"roles\":[\"" + role + "\"],\"status\":\"ACTIVE\"}")
        .getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().set("Content-Type", "application/json");
    exchange.sendResponseHeaders(200, body.length);
    exchange.getResponseBody().write(body);
  }

  private static String origin(HttpServer server) {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private record Forwarded(String method, String uri, String body, String token, String id, String roles) {}
}
