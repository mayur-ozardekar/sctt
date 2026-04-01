package org.example.graphql.model;

import java.util.List;

public record Portfolio(
    String id, String name, String baseCurrency, List<Position> positions, Money totalValue) {}
