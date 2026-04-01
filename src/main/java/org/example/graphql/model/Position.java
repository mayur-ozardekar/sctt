package org.example.graphql.model;

public record Position(String isin, String name, double numberOfShares, Money marketValue) {}
