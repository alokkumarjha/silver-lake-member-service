package com.silverlake.members;

import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Response;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.SQLException;
import java.util.Map;

@Path("v1/exports/sms")
public final class SmsExportResource {
    private final MemberService service;
    private final String exportToken;

    public SmsExportResource(MemberService service, String exportToken) {
        this.service = service;
        this.exportToken = exportToken == null ? "" : exportToken;
    }

    @GET
    @Produces("text/csv")
    public Response export(@HeaderParam("X-Tenant-ID") String tenant,
                           @HeaderParam("X-Export-Token") String suppliedToken) throws SQLException {
        if (tenant == null || tenant.isBlank() || tenant.length() > 100 || tenant.contains("/")) {
            return Response.status(400).type("application/json").entity(Map.of("error", "valid X-Tenant-ID is required")).build();
        }
        if (exportToken.isBlank()) {
            return Response.status(503).type("application/json").entity(Map.of("error", "SMS export is disabled until SMS_EXPORT_TOKEN is configured")).build();
        }
        if (suppliedToken == null || !MessageDigest.isEqual(exportToken.getBytes(StandardCharsets.UTF_8), suppliedToken.getBytes(StandardCharsets.UTF_8))) {
            return Response.status(401).type("application/json").entity(Map.of("error", "invalid export credentials")).build();
        }
        return Response.ok(service.smsExportCsv(tenant), "text/csv; charset=utf-8")
                .header("Content-Disposition", "attachment; filename=silver-lake-sms-export.csv")
                .header("Cache-Control", "no-store")
                .header("X-Content-Type-Options", "nosniff")
                .build();
    }
}
