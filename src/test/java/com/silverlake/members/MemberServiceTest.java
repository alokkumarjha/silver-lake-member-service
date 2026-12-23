package com.silverlake.members;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MemberServiceTest {
    @TempDir Path temp;

    @Test void replayIsIdempotentAndTenantScoped() throws Exception {
        try (Database database = new Database("jdbc:sqlite:" + temp.resolve("members.db"))) {
            database.initialize();
            MemberService service = new MemberService(database, new ObjectMapper());
            Map<String, Object> source = member("r-1", "2026-12-20T10:00:00Z", "Asha", "Rao", "high", 2);
            assertEquals(1, service.ingestMembers("plan-a", "eligibility", List.of(source)).get("accepted"));
            assertEquals(1, service.ingestMembers("plan-a", "eligibility", List.of(source)).get("duplicates"));
            assertNotNull(service.getMember("plan-a", MemberService.memberKey(source)));
            assertNull(service.getMember("plan-b", MemberService.memberKey(source)));
        }
    }

    @Test void newerEventWinsAndOlderReplayCannotOverwriteGoldenRecord() throws Exception {
        try (Database database = new Database("jdbc:sqlite:" + temp.resolve("events.db"))) {
            database.initialize();
            MemberService service = new MemberService(database, new ObjectMapper());
            Map<String, Object> newer = member("r-new", "2026-12-20T10:00:00Z", "Asha", "Rao", "high", 2);
            Map<String, Object> older = member("r-old", "2026-12-19T10:00:00Z", "Asha", "Rao", "low", 0);
            service.ingestMembers("plan-a", "eligibility", List.of(newer));
            service.ingestMembers("plan-a", "eligibility", List.of(older));
            Map<String, Object> golden = service.getMember("plan-a", MemberService.memberKey(newer));
            assertEquals("high", golden.get("risk_tier"));
            assertEquals(2, golden.get("open_gaps"));
        }
    }

    @Test void aliasesResolveToSameSyntheticIdentity() throws Exception {
        Map<String, Object> bob = member("1", "2026-12-20", "Bob", "Smith", "low", 0);
        Map<String, Object> robert = member("2", "2026-12-20", "Robert", "Smith", "low", 0);
        assertEquals(MemberService.memberKey(bob), MemberService.memberKey(robert));
    }

    private static Map<String, Object> member(String id, String eventTime, String first, String last, String risk, int gaps) {
        return Map.of("source_record_id", id, "event_time", eventTime, "first_name", first, "last_name", last,
                "date_of_birth", "1980-01-02", "risk_tier", risk, "open_gaps", gaps,
                "care_manager_id", "cm-1", "enrollment_status", "active");
    }
}
