package com.gridpulse.gateway.security;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebExchange;

/** POST /api/v1/auth/login: the only public business-path endpoint. Issues a short-lived HS256 JWT (iss, aud, sub, roles, iat, exp, jti). */
@RestController
public class AuthController {
    public record LoginRequest(String username, String password) {}

    private final UserDirectory users;
    private final JwtEncoder encoder;
    private final SecurityProperties props;

    public AuthController(UserDirectory users, JwtEncoder encoder, SecurityProperties props) {
        this.users = users;
        this.encoder = encoder;
        this.props = props;
    }

    @PostMapping(path = "/api/v1/auth/login", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> login(@RequestBody(required = false) LoginRequest req, ServerWebExchange ex) {
        if (req == null || req.username() == null || req.username().isBlank() || req.password() == null || req.password().isEmpty()
                || req.username().length() > 100 || req.password().length() > 200) {
            return problem(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "Invalid login request", "username and password are required.", ex);
        }
        var user = users.authenticate(req.username(), req.password());
        if (user.isEmpty()) {
            // Same answer for an unknown user and a wrong password.
            return problem(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid credentials", "Username or password is incorrect.", ex);
        }
        var now = Instant.now();
        var exp = now.plus(props.getTokenTtl());
        var claims = JwtClaimsSet.builder().issuer(props.getIssuer()).audience(List.of(props.getAudience()))
                .subject(user.get().username()).claim("roles", user.get().roles()).issuedAt(now).expiresAt(exp)
                .id(UUID.randomUUID().toString()).build();
        var token = encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims)).getTokenValue();
        return ResponseEntity.ok(Map.of("accessToken", token, "tokenType", "Bearer", "expiresInSec", props.getTokenTtl().toSeconds(),
                "username", user.get().username(), "roles", user.get().roles()));
    }

    /** Used by the frontend proxy (nginx auth_request) to protect non-gateway paths: 204 for any valid token. */
    @org.springframework.web.bind.annotation.GetMapping("/api/v1/auth/verify")
    public ResponseEntity<Void> verify() {
        return ResponseEntity.noContent().build();
    }

    /** Same, but ADMIN only (simulation control). */
    @org.springframework.web.bind.annotation.GetMapping("/api/v1/auth/verify-admin")
    public ResponseEntity<Void> verifyAdmin() {
        return ResponseEntity.noContent().build();
    }

    private static ResponseEntity<?> problem(HttpStatus status, String code, String title, String detail, ServerWebExchange ex) {
        var corr = ex.getRequest().getHeaders().getFirst("X-Correlation-Id");
        var body = new LinkedHashMap<String, Object>();
        body.put("type", "urn:gridpulse:error:" + code.toLowerCase().replace('_', '-'));
        body.put("title", title);
        body.put("status", status.value());
        body.put("code", code);
        body.put("detail", detail);
        body.put("instance", "/api/v1/auth/login");
        if (corr != null) body.put("correlationId", corr);
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(body);
    }
}
