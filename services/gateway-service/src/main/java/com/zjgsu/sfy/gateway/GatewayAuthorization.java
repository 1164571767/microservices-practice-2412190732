package com.zjgsu.sfy.gateway;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

@Component
final class GatewayAuthorization implements GlobalFilter, Ordered {
  private static final Set<String> PUBLIC_AUTH =
      Set.of("/api/auth/register", "/api/auth/login", "/api/auth/refresh");
  private static final Set<String> IDENTITY_HEADERS =
      Set.of("x-service-token", "remote-user", "x-remote-user", "x-forwarded-user",
          "x-user", "x-role", "x-roles");
  private static final Pattern BEARER = Pattern.compile("(?i)Bearer [A-Za-z0-9._~-]+");
  private static final Pattern ROLE = Pattern.compile("[A-Z_]+");
  private static final Verification UNAVAILABLE =
      new Verification(HttpStatus.SERVICE_UNAVAILABLE, null);
  private static final Verification UNAUTHENTICATED =
      new Verification(HttpStatus.UNAUTHORIZED, null);

  private final WebClient identity;

  GatewayAuthorization(@Value("${gateway.identity-url}") String url) {
    this.identity = WebClient.builder().baseUrl(url)
        .codecs(config -> config.defaultCodecs().maxInMemorySize(8192))
        .build();
  }

  @Override
  public int getOrder() {
    return -100;
  }

  @Override
  public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
    var request = exchange.getRequest();
    String path = request.getURI().getPath();
    if (path.endsWith("/")) {
      path = path.substring(0, path.length() - 1);
    }
    boolean post = request.getMethod().equals(HttpMethod.POST);
    if (post && PUBLIC_AUTH.contains(path)) {
      return chain.filter(forward(exchange, null, null));
    }

    List<String> authorization = request.getHeaders().get(HttpHeaders.AUTHORIZATION);
    if (authorization == null || authorization.size() != 1
        || !BEARER.matcher(authorization.getFirst()).matches()) {
      return unauthenticated(exchange);
    }

    String token = authorization.getFirst();
    boolean adminRequired = path.equals("/api/identity/employees")
        || path.startsWith("/api/identity/employees/")
        || (post && path.equals("/api/identity/users"));
    return verify(token).flatMap(result -> {
      if (result.status() == HttpStatus.UNAUTHORIZED) {
        return unauthenticated(exchange);
      }
      if (result.status() == HttpStatus.SERVICE_UNAVAILABLE) {
        return reject(exchange, HttpStatus.SERVICE_UNAVAILABLE, "DEPENDENCY_UNAVAILABLE",
            "Identity service unavailable");
      }
      if (adminRequired && !result.profile().roles().contains("ADMIN")) {
        return reject(exchange, HttpStatus.FORBIDDEN, "AUTH_FORBIDDEN", "ADMIN role required");
      }
      return chain.filter(forward(exchange, result.profile(), token));
    });
  }

  private Mono<Verification> verify(String authorization) {
    return identity.get().uri("/api/identity/me")
        .header(HttpHeaders.AUTHORIZATION, authorization)
        .exchangeToMono(response -> {
          if (response.statusCode().value() == 401) {
            return Mono.just(UNAUTHENTICATED);
          }
          if (response.statusCode().value() != 200) {
            return Mono.just(UNAVAILABLE);
          }
          return response.bodyToMono(Profile.class)
              .filter(Profile::valid)
              .map(profile -> new Verification(HttpStatus.OK, profile))
              .defaultIfEmpty(UNAVAILABLE);
        })
        .timeout(Duration.ofSeconds(5))
        .onErrorReturn(UNAVAILABLE);
  }

  private static ServerWebExchange forward(
      ServerWebExchange exchange, Profile profile, String authorization) {
    return exchange.mutate().request(request -> request.headers(headers -> {
      for (String connection : List.copyOf(headers.getOrEmpty(HttpHeaders.CONNECTION))) {
        for (String name : connection.split(",")) {
          headers.remove(name.trim());
        }
      }
      headers.remove(HttpHeaders.CONNECTION);
      for (String name : List.copyOf(headers.headerNames())) {
        if (isIdentityHeader(name)) {
          headers.remove(name);
        }
      }
      headers.remove(HttpHeaders.AUTHORIZATION);
      headers.set("X-Request-ID", UUID.randomUUID().toString());
      if (profile != null) {
        headers.set(HttpHeaders.AUTHORIZATION, authorization);
        headers.set("X-User-Id", profile.id().toString());
        headers.set("X-User-Roles", String.join(",", profile.roles()));
      }
    })).build();
  }

  private static boolean isIdentityHeader(String header) {
    String name = header.toLowerCase(Locale.ROOT).replace('_', '-');
    return IDENTITY_HEADERS.contains(name) || name.startsWith("x-user-")
        || name.startsWith("x-auth-") || name.startsWith("x-authenticated-")
        || name.startsWith("x-identity-");
  }

  private static Mono<Void> unauthenticated(ServerWebExchange exchange) {
    exchange.getResponse().getHeaders().set(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
    return reject(exchange, HttpStatus.UNAUTHORIZED, "AUTH_UNAUTHENTICATED",
        "Valid access token required");
  }

  static Mono<Void> reject(
      ServerWebExchange exchange, HttpStatus status, String code, String message) {
    var response = exchange.getResponse();
    response.setStatusCode(status);
    response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
    byte[] body = ("{\"code\":\"" + code + "\",\"message\":\"" + message + "\"}")
        .getBytes(StandardCharsets.UTF_8);
    return response.writeWith(Mono.just(response.bufferFactory().wrap(body)));
  }

  private record Verification(HttpStatus status, Profile profile) {}

  @JsonIgnoreProperties(ignoreUnknown = true)
  private record Profile(UUID id, List<String> roles) {
    boolean valid() {
      return id != null && roles != null && !roles.isEmpty()
          && roles.stream().allMatch(role -> role != null && ROLE.matcher(role).matches());
    }
  }
}
