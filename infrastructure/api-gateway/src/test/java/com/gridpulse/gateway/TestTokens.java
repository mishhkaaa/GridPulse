package com.gridpulse.gateway;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.MACSigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;

/** Test-only token factory (a throw-away secret that exists only in test sources). */
final class TestTokens {
    static final String SECRET = "test-only-signing-key-0123456789abcdef-test-only";

    private TestTokens() {}

    static String token(String secret, String issuer, String audience, Instant expires, List<String> roles) {
        try {
            var claims = new JWTClaimsSet.Builder().issuer(issuer).audience(audience).subject("tester").claim("roles", roles)
                    .issueTime(Date.from(Instant.now().minusSeconds(120))).expirationTime(Date.from(expires)).build();
            var jwt = new SignedJWT(new JWSHeader(JWSAlgorithm.HS256), claims);
            jwt.sign(new MACSigner(secret.getBytes(StandardCharsets.UTF_8)));
            return jwt.serialize();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String valid(List<String> roles) {
        return token(SECRET, "gridpulse-gateway", "gridpulse-api", Instant.now().plusSeconds(600), roles);
    }
}
