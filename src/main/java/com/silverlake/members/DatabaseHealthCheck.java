package com.silverlake.members;

import com.codahale.metrics.health.HealthCheck;

public final class DatabaseHealthCheck extends HealthCheck {
    private final Database database;
    public DatabaseHealthCheck(Database database) { this.database = database; }
    @Override protected Result check() {
        try { database.check(); return Result.healthy(); }
        catch (Exception exception) { return Result.unhealthy("database unavailable"); }
    }
}
