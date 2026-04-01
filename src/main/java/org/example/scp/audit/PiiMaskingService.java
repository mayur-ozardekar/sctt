package org.example.scp.audit;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Masks PII fields before an AuditEvent is handed to the dispatcher.
 *
 * <p>Strategy: field names in PII_FIELDS are replaced with a fixed redaction marker. This runs
 * in-process before any network hop, so raw PII never leaves the application in an audit payload.
 *
 * <p>Masking is recursive — nested maps (e.g. an {@code address} object containing {@code street},
 * {@code postalCode}) are traversed depth-first so no PII field survives regardless of nesting
 * depth.
 *
 * <p>For production, consider integrating with AWS Macie or a tokenization service (e.g. Vault
 * Transit) for reversible pseudonymisation.
 */
@Component
public class PiiMaskingService {

  static final String REDACTED = "[REDACTED]";

  private static final Set<String> PII_FIELDS =
      Set.of(
          "firstName",
          "lastName",
          "email",
          "dateOfBirth",
          "address",
          "street",
          "postalCode",
          "phoneNumber",
          "ssn");

  public Map<String, Object> mask(Map<String, Object> arguments) {
    if (arguments == null || arguments.isEmpty()) {
      return Map.of();
    }
    return maskRecursive(arguments);
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> maskRecursive(Map<String, Object> map) {
    Map<String, Object> masked = new HashMap<>(map.size());
    for (Map.Entry<String, Object> entry : map.entrySet()) {
      String key = entry.getKey();
      Object value = entry.getValue();
      if (isPii(key)) {
        masked.put(key, REDACTED);
      } else if (value instanceof Map) {
        masked.put(key, maskRecursive((Map<String, Object>) value));
      } else {
        masked.put(key, value);
      }
    }
    return Map.copyOf(masked);
  }

  private boolean isPii(String key) {
    return PII_FIELDS.contains(key);
  }
}
