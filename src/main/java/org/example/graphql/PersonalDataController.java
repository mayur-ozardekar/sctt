package org.example.graphql;

import org.example.graphql.model.Address;
import org.example.graphql.model.PersonalData;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.stereotype.Controller;

/**
 * Handles readPersonalData query — returns stub PII-bearing data. The GraphQL audit interceptor
 * will mask PII fields before persisting the event.
 */
@Controller
public class PersonalDataController {

  @QueryMapping
  public PersonalData readPersonalData(@Argument String personId) {
    return new PersonalData(
        personId,
        "Jane",
        "Doe",
        "jane.doe@example.com",
        "1990-01-15",
        new Address("123 Main St", "Berlin", "10115", "DE"));
  }
}
