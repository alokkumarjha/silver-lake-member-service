package com.silverlake.members;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.dropwizard.core.Application;
import io.dropwizard.core.setup.Bootstrap;
import io.dropwizard.core.setup.Environment;
import io.dropwizard.lifecycle.Managed;

import java.util.Map;

public class SilverLakeApplication extends Application<ServiceConfiguration> {
    public static void main(String[] args) throws Exception {
        String port = System.getenv().getOrDefault("PORT", "8080");
        System.setProperty("dw.server.applicationConnectors[0].port", port);
        new SilverLakeApplication().run(args);
    }

    @Override
    public String getName() {
        return "silver-lake-member-service";
    }

    @Override
    public void initialize(Bootstrap<ServiceConfiguration> bootstrap) {
        // Dropwizard's defaults are sufficient for this small API.
    }

    @Override
    public void run(ServiceConfiguration configuration, Environment environment) throws Exception {
        Database database = new Database(configuration.getDatabaseUrl());
        database.initialize();
        environment.lifecycle().manage(new Managed() {
            @Override public void start() { }
            @Override public void stop() { database.close(); }
        });

        ObjectMapper mapper = environment.getObjectMapper();
        Map<String, String> tenantKeys = Map.of();
        String rawKeys = System.getenv("TENANT_API_KEYS");
        if (rawKeys != null && !rawKeys.isBlank()) {
            tenantKeys = mapper.readValue(rawKeys, new TypeReference<>() { });
        }
        boolean production = "production".equalsIgnoreCase(System.getenv().getOrDefault("APP_ENV", "development"));
        MemberService service = new MemberService(database, mapper);
        environment.jersey().register(new MemberResource(service, tenantKeys, production));
        environment.jersey().register(new HealthResource(database));
        environment.healthChecks().register("database", new DatabaseHealthCheck(database));
    }
}
