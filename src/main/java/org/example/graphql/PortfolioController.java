package org.example.graphql;

import java.util.List;
import java.util.UUID;
import org.example.graphql.model.Money;
import org.example.graphql.model.PlaceOrderInput;
import org.example.graphql.model.PlaceOrderResult;
import org.example.graphql.model.Portfolio;
import org.example.graphql.model.Position;
import org.springframework.graphql.data.method.annotation.Argument;
import org.springframework.graphql.data.method.annotation.MutationMapping;
import org.springframework.graphql.data.method.annotation.QueryMapping;
import org.springframework.stereotype.Controller;

/**
 * Reference GraphQL resolver implementing the schema from the BRD appendix. Returns stub data — a
 * real implementation would delegate to downstream microservices.
 */
@Controller
public class PortfolioController {

  @QueryMapping
  public Portfolio loadPortfolio(@Argument String portfolioId) {
    return new Portfolio(
        portfolioId,
        "Tech Growth Fund",
        "EUR",
        List.of(
            new Position("US0378331005", "Apple Inc.", 10.0, new Money(1_750.00, "EUR")),
            new Position("US5949181045", "Microsoft Corp.", 5.0, new Money(2_100.00, "EUR"))),
        new Money(3_850.00, "EUR"));
  }

  @MutationMapping
  public PlaceOrderResult placeOrder(
      @Argument String portfolioId, @Argument PlaceOrderInput input) {
    return new PlaceOrderResult(UUID.randomUUID().toString(), "ACCEPTED", portfolioId, input);
  }
}
