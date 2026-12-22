package com.tomato.security;

import com.tomato.entity.Role;
import java.util.UUID;

public record AuthenticatedUser(UUID id, Role role) {
}
