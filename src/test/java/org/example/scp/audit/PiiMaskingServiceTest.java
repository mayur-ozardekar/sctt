package org.example.scp.audit;

import static org.example.scp.audit.PiiMaskingService.REDACTED;
import static org.junit.jupiter.api.Assertions.*;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PiiMaskingServiceTest {

  private final PiiMaskingService service = new PiiMaskingService();

  @Test
  void masksPiiFields() {
    Map<String, Object> args = new HashMap<>();
    args.put("firstName", "Jane");
    args.put("lastName", "Doe");
    args.put("email", "jane@example.com");
    args.put("portfolioId", "portfolio-123");

    Map<String, Object> result = service.mask(args);

    assertEquals(REDACTED, result.get("firstName"));
    assertEquals(REDACTED, result.get("lastName"));
    assertEquals(REDACTED, result.get("email"));
    assertEquals("portfolio-123", result.get("portfolioId"));
  }

  @Test
  void handlesEmptyMap() {
    assertTrue(service.mask(Map.of()).isEmpty());
    assertTrue(service.mask(null).isEmpty());
  }

  @Test
  void preservesNonPiiFields() {
    Map<String, Object> args = Map.of("isin", "US0378331005", "side", "BUY", "numberOfShares", 5.0);
    Map<String, Object> result = service.mask(args);

    assertEquals("US0378331005", result.get("isin"));
    assertEquals("BUY", result.get("side"));
    assertEquals(5.0, result.get("numberOfShares"));
  }

  @Test
  void masksNestedPiiFieldsInsideAddressObject() {
    Map<String, Object> address = new HashMap<>();
    address.put("street", "123 Main St");
    address.put("postalCode", "10001");
    address.put("city", "Berlin");

    Map<String, Object> args = new HashMap<>();
    args.put("personId", "p-123");
    args.put("address", address);

    Map<String, Object> result = service.mask(args);

    // "address" key is itself a PII field — the whole object is redacted at the top level
    assertEquals(REDACTED, result.get("address"));
    assertEquals("p-123", result.get("personId"));
  }

  @Test
  void masksDeepNestedNonPiiParentWithPiiChild() {
    Map<String, Object> contactInfo = new HashMap<>();
    contactInfo.put("phoneNumber", "555-1234");
    contactInfo.put("preferredChannel", "email-label");

    Map<String, Object> args = new HashMap<>();
    args.put("userId", "u-1");
    args.put("contactInfo", contactInfo);

    Map<String, Object> result = service.mask(args);

    // contactInfo is not a PII key itself, so the nested map is recursed into
    @SuppressWarnings("unchecked")
    Map<String, Object> maskedContact = (Map<String, Object>) result.get("contactInfo");
    assertNotNull(maskedContact);
    assertEquals(REDACTED, maskedContact.get("phoneNumber"));
    assertEquals("email-label", maskedContact.get("preferredChannel"));
    assertEquals("u-1", result.get("userId"));
  }
}
