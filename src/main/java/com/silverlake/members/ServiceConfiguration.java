package com.silverlake.members;

import io.dropwizard.core.Configuration;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import com.fasterxml.jackson.annotation.JsonProperty;

public class ServiceConfiguration extends Configuration {
    @Valid
    @NotBlank
    private String databaseUrl = System.getenv().getOrDefault("DATABASE_URL", "jdbc:sqlite:./silver_lake.db");

    @JsonProperty
    public String getDatabaseUrl() {
        return databaseUrl;
    }

    @JsonProperty
    public void setDatabaseUrl(String databaseUrl) {
        this.databaseUrl = databaseUrl;
    }
}
