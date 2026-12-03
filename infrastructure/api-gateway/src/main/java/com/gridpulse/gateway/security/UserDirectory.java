package com.gridpulse.gateway.security;

import java.util.List;
import java.util.Optional;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

/** The two provisioned accounts. Passwords are only ever compared through BCrypt; the clear text from the environment is hashed once at startup. */
@Component
public class UserDirectory {
    public record User(String username, String passwordHash, List<String> roles) {}

    private final PasswordEncoder encoder = new BCryptPasswordEncoder(10);
    private final List<User> users;
    /** Compared against when the username is unknown, so unknown user and wrong password take comparable time. */
    private final String dummyHash = encoder.encode("not-a-real-password");

    public UserDirectory(SecurityProperties p) {
        this.users = List.of(
                build(p.getOperator(), List.of("OPERATOR")),
                build(p.getAdmin(), List.of("ADMIN", "OPERATOR")));
    }

    private User build(SecurityProperties.Account a, List<String> roles) {
        String hash = !a.getPasswordHash().isBlank() ? a.getPasswordHash()
                : !a.getPassword().isBlank() ? encoder.encode(a.getPassword()) : "";
        return new User(a.getUsername(), hash, roles);
    }

    public Optional<User> authenticate(String username, String password) {
        var user = users.stream().filter(u -> u.username().equals(username) && !u.passwordHash().isBlank()).findFirst();
        boolean ok = encoder.matches(password == null ? "" : password, user.map(User::passwordHash).orElse(dummyHash));
        return ok ? user : Optional.empty();
    }

    public int enabledAccounts() {
        return (int) users.stream().filter(u -> !u.passwordHash().isBlank()).count();
    }
}
