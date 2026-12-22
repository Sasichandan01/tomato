package com.tomato.config;

import com.tomato.entity.Role;
import com.tomato.entity.User;
import com.tomato.repository.UserRepository;
import com.tomato.service.AuthService;
import java.time.Instant;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

@Component
public class AdminAccountInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AdminAccountInitializer.class);

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final String adminEmail;
    private final String adminPassword;

    public AdminAccountInitializer(
            UserRepository userRepository,
            PasswordEncoder passwordEncoder,
            @Value("${app.admin.email:}") String adminEmail,
            @Value("${app.admin.password:}") String adminPassword) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.adminEmail = adminEmail;
        this.adminPassword = adminPassword;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (adminEmail.isBlank() || adminPassword.isBlank()) {
            return;
        }

        String normalizedEmail = AuthService.normalizeEmail(adminEmail);
        if (userRepository.existsByEmail(normalizedEmail)) {
            return;
        }

        User admin = new User(
                UUID.randomUUID(),
                Role.ADMIN,
                normalizedEmail,
                "Admin",
                passwordEncoder.encode(adminPassword),
                Instant.now()
        );
        userRepository.save(admin);
        log.info("Created initial admin account: {}", normalizedEmail);
    }
}
