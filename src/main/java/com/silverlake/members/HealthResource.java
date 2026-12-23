package com.silverlake.members;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.Map;

@Path("health")
@Produces(MediaType.APPLICATION_JSON)
public final class HealthResource {
    private final Database database;
    public HealthResource(Database database) { this.database = database; }
    @GET @Path("live") public Map<String, String> live() { return Map.of("status", "ok"); }
    @GET @Path("ready") public Response ready() {
        try { database.check(); return Response.ok(Map.of("status", "ready")).build(); }
        catch (Exception exception) { return Response.status(503).entity(Map.of("status", "not_ready")).build(); }
    }
}
