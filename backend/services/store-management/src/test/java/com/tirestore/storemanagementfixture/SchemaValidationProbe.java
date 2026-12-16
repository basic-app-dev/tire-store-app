package com.tirestore.storemanagementfixture;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

// Loaded explicitly by the validation test and outside Spring Boot's entity scan.
@Entity
@Table(name = "isolation_missing_for_validation")
public class SchemaValidationProbe {
    @Id
    private Long id;
}
