package org.example.graphql.model;

public record PlaceOrderResult(
    String orderId, String status, String portfolioId, PlaceOrderInput requested) {}
