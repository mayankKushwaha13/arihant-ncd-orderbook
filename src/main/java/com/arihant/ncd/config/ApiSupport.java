package com.arihant.ncd.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Component
class RequestIdFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(RequestIdFilter.class);
    private final MeterRegistry registry;
    private final ObjectMapper mapper = new ObjectMapper();

    RequestIdFilter(MeterRegistry registry) { this.registry = registry; }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String id = Optional.ofNullable(request.getHeader("X-Request-Id"))
                .filter(value -> value.matches("[A-Za-z0-9._-]{1,80}"))
                .orElse(UUID.randomUUID().toString());
        response.setHeader("X-Request-Id", id);
        request.setAttribute("requestId", id);
        long start = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } finally {
            long elapsed = System.nanoTime() - start;
            String route = request.getRequestURI().replaceAll("/[0-9a-fA-F-]{36}", "/{id}");
            Timer.builder("ncd_http_request_duration_seconds")
                    .description("HTTP request latency by route and status")
                    .tag("route", route)
                    .tag("method", request.getMethod())
                    .tag("status", Integer.toString(response.getStatus()))
                    .publishPercentileHistogram()
                    .register(registry)
                    .record(elapsed, TimeUnit.NANOSECONDS);
            try {
                log.info("{}", mapper.writeValueAsString(Map.of(
                        "event", "http_request",
                        "request_id", id,
                        "method", request.getMethod(),
                        "route", route,
                        "status", response.getStatus(),
                        "duration_ms", TimeUnit.NANOSECONDS.toMillis(elapsed)
                )));
            } catch (Exception ignored) {
                log.info("http_request request_id={} method={} route={} status={} duration_ms={}",
                        id, request.getMethod(), route, response.getStatus(), TimeUnit.NANOSECONDS.toMillis(elapsed));
            }
        }
    }
}

@RestControllerAdvice
class ApiErrors {
    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<?> validation() {
        return ResponseEntity.unprocessableEntity().body(Map.of("error", "validation_failed"));
    }

    @ExceptionHandler(org.springframework.http.converter.HttpMessageNotReadableException.class)
    ResponseEntity<?> malformed() {
        return ResponseEntity.unprocessableEntity().body(Map.of("error", "malformed_json"));
    }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<?> api(ApiException exception) {
        return ResponseEntity.status(exception.status).body(Map.of("error", exception.reason));
    }

    @ExceptionHandler(org.springframework.dao.DuplicateKeyException.class)
    ResponseEntity<?> duplicate() {
        return ResponseEntity.status(409).body(Map.of("error", "already_exists"));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<?> other(Exception exception) {
        return ResponseEntity.status(500).body(Map.of("error", "internal_error"));
    }
}
