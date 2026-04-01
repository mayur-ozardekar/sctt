package org.example.scp.audit;

import java.util.List;

/**
 * Lightweight value object carrying the audit-relevant claims extracted from a validated JWT. Only
 * non-PII identifiers are surfaced here; raw token bytes are never stored.
 */
public record JwtAuditContext(
    String subject,
    String userId,
    String sessionId,
    List<String> permissions,
    boolean mfaVerified) {}
