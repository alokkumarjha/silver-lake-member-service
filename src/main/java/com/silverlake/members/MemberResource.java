package com.silverlake.members;

import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DefaultValue;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

@Path("/")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public final class MemberResource {
    private final MemberService service;
    private final Map<String, String> tenantKeys;
    private final boolean production;

    public MemberResource(MemberService service, Map<String, String> tenantKeys, boolean production) {
        this.service = service;
        this.tenantKeys = tenantKeys;
        this.production = production;
    }

    @GET @Path("admin/status")
    public Response status(@HeaderParam("X-Tenant-ID") String tenant, @HeaderParam("X-Tenant-Key") String key) throws SQLException {
        Response auth = authorize(tenant, key); return auth == null ? Response.ok(service.status(tenant)).build() : auth;
    }

    @POST @Path("v1/ingest/members")
    public Response ingestMembers(@HeaderParam("X-Tenant-ID") String tenant, @HeaderParam("X-Tenant-Key") String key, Map<String, Object> body) throws SQLException {
        Response auth = authorize(tenant, key); if (auth != null) return auth;
        String source = source(body); List<Map<String, Object>> records = records(body);
        if (source == null || records == null || records.size() > 1000) return bad("source and up to 1000 records are required");
        return Response.ok(service.ingestMembers(tenant, source, records)).build();
    }

    @POST @Path("v1/ingest/claims")
    public Response ingestClaims(@HeaderParam("X-Tenant-ID") String tenant, @HeaderParam("X-Tenant-Key") String key, Map<String, Object> body) throws SQLException {
        Response auth = authorize(tenant, key); if (auth != null) return auth;
        String source = source(body); List<Map<String, Object>> records = records(body);
        if (source == null || records == null || records.size() > 1000) return bad("source and up to 1000 records are required");
        return Response.ok(service.ingestClaims(tenant, source, records)).build();
    }

    @GET @Path("v1/members/{memberKey}")
    public Response member(@HeaderParam("X-Tenant-ID") String tenant, @HeaderParam("X-Tenant-Key") String key, @PathParam("memberKey") String memberKey) throws SQLException {
        Response auth = authorize(tenant, key); if (auth != null) return auth;
        Map<String, Object> result = service.getMember(tenant, memberKey);
        return result == null ? Response.status(404).entity(Map.of("error", "member not found")).build() : Response.ok(result).build();
    }

    @GET @Path("v1/members")
    public Response members(@HeaderParam("X-Tenant-ID") String tenant, @HeaderParam("X-Tenant-Key") String key,
                            @QueryParam("page") @DefaultValue("1") int page, @QueryParam("page_size") @DefaultValue("25") int size) throws SQLException {
        Response auth = authorize(tenant, key); if (auth != null) return auth;
        if (!validPage(page, size)) return bad("page must be positive and page_size must be 1..100");
        return Response.ok(service.listMembers(tenant, page, size)).build();
    }

    @POST @Path("v1/members/search")
    public Response search(@HeaderParam("X-Tenant-ID") String tenant, @HeaderParam("X-Tenant-Key") String key, Map<String, Object> body) throws SQLException {
        Response auth = authorize(tenant, key); if (auth != null) return auth;
        String query = body.get("q") == null ? "" : body.get("q").toString().trim();
        int page = integer(body.get("page"), 1), size = integer(body.get("page_size"), 25);
        if (query.isBlank() || !validPage(page, size)) return bad("q is required; page_size must be 1..100");
        return Response.ok(service.searchMembers(tenant, query, page, size)).build();
    }

    @GET @Path("v1/care-managers/{managerId}/worklist")
    public Response worklist(@HeaderParam("X-Tenant-ID") String tenant, @HeaderParam("X-Tenant-Key") String key,
                             @PathParam("managerId") String managerId, @QueryParam("page") @DefaultValue("1") int page,
                             @QueryParam("page_size") @DefaultValue("25") int size) throws SQLException {
        Response auth = authorize(tenant, key); if (auth != null) return auth;
        if (!validPage(page, size)) return bad("page must be positive and page_size must be 1..100");
        return Response.ok(service.worklist(tenant, managerId, page, size)).build();
    }

    @POST @Path("v1/outcomes")
    public Response createOutcome(@HeaderParam("X-Tenant-ID") String tenant, @HeaderParam("X-Tenant-Key") String key, Map<String, Object> body) throws SQLException {
        Response auth = authorize(tenant, key); if (auth != null) return auth;
        if (body.get("member_key") == null || body.get("care_manager_id") == null || body.get("outcome") == null) return bad("member_key, care_manager_id and outcome are required");
        if (!service.memberExists(tenant, body.get("member_key").toString())) return Response.status(404).entity(Map.of("error", "member not found")).build();
        return Response.status(201).entity(service.createOutcome(tenant, body)).build();
    }

    @GET @Path("v1/outcomes")
    public Response outcomes(@HeaderParam("X-Tenant-ID") String tenant, @HeaderParam("X-Tenant-Key") String key,
                             @QueryParam("member_key") String memberKey) throws SQLException {
        Response auth = authorize(tenant, key); return auth == null ? Response.ok(service.outcomes(tenant, memberKey)).build() : auth;
    }

    private Response authorize(String tenant, String suppliedKey) {
        if (tenant == null || tenant.isBlank() || tenant.length() > 100 || tenant.contains("/")) return bad("valid X-Tenant-ID is required");
        String expected = tenantKeys.get(tenant);
        if (expected == null && production) return Response.status(503).entity(Map.of("error", "tenant credentials are not configured")).build();
        if (expected != null && (suppliedKey == null || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), suppliedKey.getBytes(StandardCharsets.UTF_8)))) {
            return Response.status(401).entity(Map.of("error", "invalid tenant credentials")).build();
        }
        return null;
    }

    private static String source(Map<String, Object> body) { Object value = body.get("source"); return value == null || value.toString().isBlank() ? null : value.toString(); }
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> records(Map<String, Object> body) {
        Object value = body.get("records");
        if (!(value instanceof List<?> list)) return null;
        for (Object row : list) if (!(row instanceof Map<?, ?>)) return null;
        return (List<Map<String, Object>>) value;
    }
    private static boolean validPage(int page, int size) { return page > 0 && size > 0 && size <= 100; }
    private static int integer(Object value, int fallback) { try { return value == null ? fallback : Integer.parseInt(value.toString()); } catch (NumberFormatException exception) { return -1; } }
    private static Response bad(String message) { return Response.status(400).entity(Map.of("error", message)).build(); }
}
