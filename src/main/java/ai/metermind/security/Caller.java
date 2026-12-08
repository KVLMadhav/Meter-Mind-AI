package ai.metermind.security;

import java.util.UUID;

/** The authenticated caller. tenantId always comes from here, never from a request. */
public record Caller(UUID tenantId, UUID userId, UUID familyId) {}
