package com.gridpulse.gateway.security;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Gateway authentication settings. Nothing here has a usable default for a secret: the signing key and the account passwords come from the
 * environment (docs/architecture/08-security-and-assumptions.md, ADR-0020). An account with neither a password nor a hash is disabled.
 */
@ConfigurationProperties("gridpulse.security")
public class SecurityProperties {
    /** HS256 signing key (at least 32 bytes). Required: the gateway refuses to start without it. */
    private String jwtSecret = "";
    private String issuer = "gridpulse-gateway";
    private String audience = "gridpulse-api";
    private Duration tokenTtl = Duration.ofMinutes(30);
    private Account operator = new Account("operator");
    private Account admin = new Account("admin");

    public static class Account {
        private String username;
        /** BCrypt hash (preferred). */
        private String passwordHash = "";
        /** Development convenience only: plain text from the environment, hashed in memory at startup, never stored or logged. */
        private String password = "";

        public Account() {}

        Account(String username) { this.username = username; }

        public String getUsername() { return username; }
        public void setUsername(String v) { this.username = v; }
        public String getPasswordHash() { return passwordHash; }
        public void setPasswordHash(String v) { this.passwordHash = v; }
        public String getPassword() { return password; }
        public void setPassword(String v) { this.password = v; }
    }

    public String getJwtSecret() { return jwtSecret; }
    public void setJwtSecret(String v) { this.jwtSecret = v; }
    public String getIssuer() { return issuer; }
    public void setIssuer(String v) { this.issuer = v; }
    public String getAudience() { return audience; }
    public void setAudience(String v) { this.audience = v; }
    public Duration getTokenTtl() { return tokenTtl; }
    public void setTokenTtl(Duration v) { this.tokenTtl = v; }
    public Account getOperator() { return operator; }
    public void setOperator(Account v) { this.operator = v; }
    public Account getAdmin() { return admin; }
    public void setAdmin(Account v) { this.admin = v; }
}
