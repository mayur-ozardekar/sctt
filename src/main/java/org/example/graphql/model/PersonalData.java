package org.example.graphql.model;

public record PersonalData(
    String id,
    String firstName,
    String lastName,
    String email,
    String dateOfBirth,
    Address address) {}
