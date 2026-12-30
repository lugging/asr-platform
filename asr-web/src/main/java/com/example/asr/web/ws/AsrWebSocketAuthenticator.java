package com.example.asr.web.ws;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.util.UriComponentsBuilder;
import org.springframework.web.util.UriUtils;

/**
 * Constant-time token authenticator supporting `?token=<token>` query parameter
 * and `Authorization: Bearer <token>` header per API.md section 2.
 */
public final class AsrWebSocketAuthenticator {

    private AsrWebSocketAuthenticator() {}

    public static boolean isAuthorized(WebSocketSession session, List<String> allowedTokens) {
        if (allowedTokens == null || allowedTokens.isEmpty()) {
            return true;
        }
        String token = extractQueryToken(session.getUri());
        if (token == null || token.isEmpty()) {
            token = extractBearerHeaderToken(session.getHandshakeHeaders());
        }
        if (token == null || token.isEmpty()) {
            return false;
        }

        byte[] suppliedBytes = token.getBytes(StandardCharsets.UTF_8);
        for (String candidate : allowedTokens) {
            if (MessageDigest.isEqual(candidate.getBytes(StandardCharsets.UTF_8), suppliedBytes)) {
                return true;
            }
        }
        return false;
    }

    private static String extractQueryToken(URI uri) {
        if (uri == null || uri.getRawQuery() == null) {
            return null;
        }
        String raw = UriComponentsBuilder.fromUri(uri).build(true).getQueryParams().getFirst("token");
        if (raw == null) {
            return null;
        }
        return UriUtils.decode(raw, StandardCharsets.UTF_8);
    }

    private static String extractBearerHeaderToken(HttpHeaders headers) {
        if (headers == null) {
            return null;
        }
        String authHeader = headers.getFirst(HttpHeaders.AUTHORIZATION);
        if (authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return authHeader.substring(7).strip();
        }
        return null;
    }
}
