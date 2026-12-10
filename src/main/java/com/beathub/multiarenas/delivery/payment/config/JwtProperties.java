package com.beathub.multiarenas.delivery.payment.config;

import jakarta.annotation.PostConstruct;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

@Data
@Configuration
@ConfigurationProperties(prefix = "security.jwt")
public class JwtProperties {

    private static final int MIN_SECRET_BYTES = 32;

    private String secretKey;
    private long expirationMs = 86400000L;
    private String issuer = "beathub-auth-service";

    @PostConstruct
    public void validate() {
        if (secretKey == null || secretKey.isBlank()) {
            throw new IllegalStateException(
                    "JWT_SECRET (security.jwt.secret-key) es obligatorio y no puede estar vacío.");
        }
        String trimmed = secretKey.trim();
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (trimmed.startsWith("${") || lower.contains("your_jwt_secret") || lower.contains("changeme")
                || lower.contains("change_me") || lower.contains("replace_me")) {
            throw new IllegalStateException(
                    "JWT_SECRET (security.jwt.secret-key) contiene un valor de ejemplo o placeholder no permitido.");
        }
        if (trimmed.getBytes(StandardCharsets.UTF_8).length < MIN_SECRET_BYTES) {
            throw new IllegalStateException(
                    "JWT_SECRET (security.jwt.secret-key) debe tener al menos 32 bytes (256 bits) para HS256.");
        }
    }
}
