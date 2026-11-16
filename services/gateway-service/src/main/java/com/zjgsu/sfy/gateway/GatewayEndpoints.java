package com.zjgsu.sfy.gateway;

import java.nio.file.Path;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.FileSystemResource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.reactive.function.server.RequestPredicates;
import org.springframework.web.reactive.function.server.RouterFunction;
import org.springframework.web.reactive.function.server.RouterFunctions;
import org.springframework.web.reactive.function.server.ServerResponse;
import org.springframework.web.server.WebFilter;

@Configuration(proxyBeanMethods = false)
class GatewayEndpoints {
  @Bean
  WebFilter publicRequestBoundary() {
    return (exchange, chain) -> {
      var uri = exchange.getRequest().getURI();
      String path = uri.getRawPath();
      if (!path.equals(uri.normalize().getRawPath()) || path.contains("//")
          || path.contains("%") || path.contains("\\") || path.contains(";")) {
        return GatewayAuthorization.reject(exchange, HttpStatus.BAD_REQUEST, "INVALID_PATH",
            "Use a canonical request path");
      }
      if (within(path, "/internal")) {
        exchange.getResponse().setStatusCode(HttpStatus.NOT_FOUND);
        return exchange.getResponse().setComplete();
      }
      return chain.filter(exchange);
    };
  }

  @Bean
  RouterFunction<ServerResponse> publicEndpoints(@Value("${gateway.public-dir}") String publicDir) {
    var index = new FileSystemResource(Path.of(publicDir, "index.html"));
    var read = RequestPredicates.methods(HttpMethod.GET, HttpMethod.HEAD);
    var health = RequestPredicates.path("/api/health").or(RequestPredicates.path("/gateway-health"));
    return RouterFunctions.route(read.and(health),
            request -> ServerResponse.ok().bodyValue(Map.of("status", "UP")))
        .andRoute(read.and(request -> {
          String path = request.path();
          String lastSegment = path.substring(path.lastIndexOf('/') + 1);
          return !within(path, "/api") && !within(path, "/actuator")
              && !within(path, "/assets") && !within(path, "/images")
              && !lastSegment.contains(".");
        }), request -> index.isReadable()
            ? ServerResponse.ok().contentType(MediaType.TEXT_HTML).bodyValue(index)
            : ServerResponse.notFound().build());
  }

  private static boolean within(String path, String prefix) {
    return path.equals(prefix) || path.startsWith(prefix + "/");
  }
}
