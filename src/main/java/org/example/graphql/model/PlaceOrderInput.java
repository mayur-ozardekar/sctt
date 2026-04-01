package org.example.graphql.model;

public record PlaceOrderInput(String isin, String side, double numberOfShares) {}
