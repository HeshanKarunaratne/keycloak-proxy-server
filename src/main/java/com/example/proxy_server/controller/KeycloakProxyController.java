package com.example.proxy_server.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

import java.net.URI;

/**
 * @author Heshan Karunaratne
 */
@RestController
@RequestMapping("/")
@Slf4j
public class KeycloakProxyController {

    private final WebClient webClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Value("${proxy.target-base-url}")
    private String targetBaseUrl;

    public KeycloakProxyController(WebClient webClient) {
        this.webClient = webClient;
    }

    @RequestMapping("/**")
    public ResponseEntity<String> proxyAll(
            HttpServletRequest request,
            @RequestBody(required = false) String body,
            HttpMethod method,
            @RequestHeader HttpHeaders headers
    ) {
        String fullPath = request.getRequestURI();
        String queryString = request.getQueryString();

        String path = fullPath.startsWith("/realms/master")
                ? fullPath.substring("/realms/master".length())
                : fullPath;

        if (queryString != null && !queryString.isBlank()) {
            path += "?" + queryString;
        }

        log.info("========== PROXY REQUEST ==========");
        log.info("INCOMING {} {}", method, path);

        if (body != null && !body.isBlank()) log.info("BODY {}", body);

        try {

            if (isScimPut(path, method)) return handleScimPut(path, body, headers);
            return forwardRequest(method, path, body, headers);

        } catch (Exception e) {
            log.error("Proxy error", e);
            return ResponseEntity.internalServerError()
                    .body("Proxy failure: " + e.getMessage());
        }

    }

    private boolean isScimPut(String path, HttpMethod method) {
        String cleanPath = path.split("\\?")[0];
        return method == HttpMethod.PUT &&
               cleanPath.matches("^/scim/v2/Users/[^/]+$");
    }

    private String extractUserId(String path) {
        String cleanPath = path.split("\\?")[0];
        return cleanPath.substring(cleanPath.lastIndexOf("/") + 1);
    }

    private ResponseEntity<String> handleScimPut(
            String path,
            String body,
            HttpHeaders headers
    ) throws Exception {
        JsonNode jsonNode = objectMapper.readTree(body);

        if (!(jsonNode instanceof ObjectNode objectNode)) {
            log.error("Invalid SCIM payload: not a JSON object");
            return ResponseEntity.badRequest()
                    .body("SCIM payload must be a JSON object");
        }


        String idFromPath = extractUserId(path);
        String idFromBody = objectNode.has("id") ? objectNode.get("id").asText() : null;

        if (idFromBody == null) {
            log.info("SCIM PUT: no 'id' in body, injecting id={}", idFromPath);
        } else if (!idFromBody.equals(idFromPath)) {
            log.warn("SCIM PUT: id mismatch — path={} body={}, overwriting with path id", idFromPath, idFromBody);
        }

        objectNode.put("id", idFromPath);
        log.info("SCIM PUT: forwarding with injected id={}", idFromPath);

        String modifiedBody = objectMapper.writeValueAsString(objectNode);
        log.info("Modified Body sent to Keycloak: {}", modifiedBody);


        ResponseEntity<String> response = forwardRequest(
                HttpMethod.PUT,
                path,
                modifiedBody,
                headers
        );

        log.info("Keycloak Response Status: {}, Body: {}", response.getStatusCode(), response.getBody());
        log.info("========== SCIM PUT REQUEST ENDED ==========");
        return response;

    }

    private ResponseEntity<String> forwardRequest(
            HttpMethod method,
            String path,
            String body,
            HttpHeaders incomingHeaders
    ) {
        URI uri;
        try {
            uri = URI.create(targetBaseUrl + path);
        } catch (Exception e) {
            log.error("Invalid URI: {}", targetBaseUrl + path);
            return ResponseEntity.badRequest().body("Invalid URI");
        }

        log.info("FORWARDING {} {}", method, uri);

        WebClient.RequestBodySpec requestSpec = webClient
                .method(method)
                .uri(uri);

        incomingHeaders.forEach((name, values) -> {
            if (!name.equalsIgnoreCase(HttpHeaders.HOST)
                && !name.equalsIgnoreCase(HttpHeaders.CONTENT_LENGTH)
                && !name.equalsIgnoreCase(HttpHeaders.TRANSFER_ENCODING)) { // <-- ADD THIS
                values.forEach(value -> requestSpec.header(name, value));
            }
        });

        try {
            WebClient.ResponseSpec responseSpec;

            if (body != null && !body.isBlank()
                && method != HttpMethod.GET
                && method != HttpMethod.DELETE) {
                responseSpec = requestSpec.bodyValue(body).retrieve();
            } else {
                responseSpec = requestSpec.retrieve();
            }

            ResponseEntity<String> responseEntity = responseSpec
                    .onStatus(
                            HttpStatusCode::isError,
                            response -> response.bodyToMono(String.class)
                                    .flatMap(errBody -> Mono.error(
                                            new RawHttpException(response.statusCode().value(), errBody)
                                    ))
                    )
                    .toEntity(String.class)
                    .block();

            assert responseEntity != null;
            log.info("RESPONSE {} | body={}", responseEntity.getStatusCode(), responseEntity.getBody());
            return buildResponse(responseEntity.getStatusCode().value(),
                    responseEntity.getHeaders(), responseEntity.getBody());

        } catch (RawHttpException e) {
            log.warn("RESPONSE {} (error) | body={}", e.status, e.body);
            return buildResponse(e.status, null, e.body);

        } catch (Exception e) {
            log.error("RESPONSE 500 | Proxy failure: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError()
                    .body("Proxy failure: " + e.getMessage());
        }
    }

    private ResponseEntity<String> buildResponse(int status, org.springframework.http.HttpHeaders headers, String body) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(status);
        if (headers != null) {
            headers.forEach((name, values) -> {

                if (!name.equalsIgnoreCase(HttpHeaders.TRANSFER_ENCODING)
                    && !name.equalsIgnoreCase(HttpHeaders.CONNECTION)
                    && !name.equalsIgnoreCase("Keep-Alive")) {
                    values.forEach(value -> builder.header(name, value));
                }
            });
        }
        return builder.body(body);
    }

    static class RawHttpException extends RuntimeException {
        final int status;
        final String body;

        RawHttpException(int status, String body) {
            super("HTTP " + status);
            this.status = status;
            this.body = body;
        }
    }

}