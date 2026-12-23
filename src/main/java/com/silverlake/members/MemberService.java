package com.silverlake.members;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class MemberService {
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() { };
    private final Database database;
    private final ObjectMapper mapper;

    public MemberService(Database database, ObjectMapper mapper) {
        this.database = database;
        this.mapper = mapper;
    }

    public Map<String, Object> ingestMembers(String tenantId, String source, List<Map<String, Object>> records) throws SQLException {
        int accepted = 0;
        int duplicates = 0;
        int rejected = 0;
        List<Map<String, Object>> errors = new ArrayList<>();
        try (Connection connection = database.connection()) {
            connection.setAutoCommit(false);
            for (int index = 0; index < records.size(); index++) {
                Map<String, Object> record = records.get(index);
                String memberKey;
                String recordId;
                long eventTime;
                String payload;
                try {
                    memberKey = memberKey(record);
                    recordId = sourceRecordId(record);
                    eventTime = eventTime(record);
                    payload = mapper.writeValueAsString(record);
                } catch (Exception exception) {
                    rejected++;
                    errors.add(Map.of("index", index, "error", "invalid member identity, timestamp or JSON"));
                    continue;
                }

                if (sourceEventExists(connection, tenantId, source, recordId, eventTime)) {
                    duplicates++;
                    continue;
                }
                try (PreparedStatement insertEvent = connection.prepareStatement(
                        "INSERT INTO source_events(tenant_id, source, source_record_id, event_time_ms, member_key, payload) VALUES (?, ?, ?, ?, ?, ?)")) {
                    insertEvent.setString(1, tenantId);
                    insertEvent.setString(2, source);
                    insertEvent.setString(3, recordId);
                    insertEvent.setLong(4, eventTime);
                    insertEvent.setString(5, memberKey);
                    insertEvent.setString(6, payload);
                    insertEvent.executeUpdate();
                }

                Long currentEvent = currentEventTime(connection, tenantId, memberKey);
                if (currentEvent == null) {
                    insertGolden(connection, tenantId, memberKey, eventTime, payload, record);
                } else if (eventTime > currentEvent) {
                    updateGolden(connection, tenantId, memberKey, eventTime, payload, record);
                }
                accepted++;
            }
            insertRun(connection, tenantId, source, accepted, duplicates, rejected);
            connection.commit();
        } catch (SQLException exception) {
            throw exception;
        }
        return Map.of("accepted", accepted, "duplicates", duplicates, "rejected", rejected, "errors", errors);
    }

    public Map<String, Object> ingestClaims(String tenantId, String source, List<Map<String, Object>> records) throws SQLException {
        int accepted = 0;
        int duplicates = 0;
        int rejected = 0;
        List<Map<String, Object>> errors = new ArrayList<>();
        try (Connection connection = database.connection()) {
            connection.setAutoCommit(false);
            for (int index = 0; index < records.size(); index++) {
                Map<String, Object> record = records.get(index);
                Object id = first(record, "claim_id", "id", "claim_number");
                if (id == null || id.toString().isBlank()) {
                    rejected++;
                    errors.add(Map.of("index", index, "error", "claim_id, id or claim_number is required"));
                    continue;
                }
                String claimId = id.toString();
                if (claimExists(connection, tenantId, source, claimId)) {
                    duplicates++;
                    continue;
                }
                try (PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO claim_events(tenant_id, source, claim_id, member_key, payload) VALUES (?, ?, ?, ?, ?)")) {
                    statement.setString(1, tenantId);
                    statement.setString(2, source);
                    statement.setString(3, claimId);
                    statement.setString(4, record.get("member_key") == null ? null : record.get("member_key").toString());
                    statement.setString(5, mapper.writeValueAsString(record));
                    statement.executeUpdate();
                } catch (Exception exception) {
                    throw new SQLException("claim insert failed", exception);
                }
                accepted++;
            }
            insertRun(connection, tenantId, source, accepted, duplicates, rejected);
            connection.commit();
        }
        return Map.of("accepted", accepted, "duplicates", duplicates, "rejected", rejected, "errors", errors);
    }

    public Map<String, Object> getMember(String tenantId, String memberKey) throws SQLException {
        try (Connection connection = database.connection(); PreparedStatement statement = connection.prepareStatement(
                "SELECT member_key, event_time_ms, payload FROM golden_members WHERE tenant_id=? AND member_key=?")) {
            statement.setString(1, tenantId);
            statement.setString(2, memberKey);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? memberView(result) : null;
            }
        }
    }

    public Map<String, Object> listMembers(String tenantId, int page, int pageSize) throws SQLException {
        long total = count("SELECT COUNT(*) FROM golden_members WHERE tenant_id=?", tenantId);
        List<Map<String, Object>> items = readMembers(
                "SELECT member_key, event_time_ms, payload FROM golden_members WHERE tenant_id=? ORDER BY member_key LIMIT ? OFFSET ?",
                tenantId, pageSize, (long) (page - 1) * pageSize);
        return page(items, page, pageSize, total);
    }

    public Map<String, Object> searchMembers(String tenantId, String query, int page, int pageSize) throws SQLException {
        String pattern = "%" + query.toLowerCase(Locale.ROOT) + "%";
        long total;
        try (Connection connection = database.connection(); PreparedStatement statement = connection.prepareStatement(
                "SELECT COUNT(*) FROM golden_members WHERE tenant_id=? AND LOWER(search_text) LIKE ?")) {
            statement.setString(1, tenantId);
            statement.setString(2, pattern);
            try (ResultSet result = statement.executeQuery()) { result.next(); total = result.getLong(1); }
        }
        List<Map<String, Object>> items = new ArrayList<>();
        try (Connection connection = database.connection(); PreparedStatement statement = connection.prepareStatement(
                "SELECT member_key, event_time_ms, payload FROM golden_members WHERE tenant_id=? AND LOWER(search_text) LIKE ? ORDER BY member_key LIMIT ? OFFSET ?")) {
            statement.setString(1, tenantId);
            statement.setString(2, pattern);
            statement.setInt(3, pageSize);
            statement.setLong(4, (long) (page - 1) * pageSize);
            try (ResultSet result = statement.executeQuery()) { while (result.next()) items.add(memberView(result)); }
        }
        return page(items, page, pageSize, total);
    }

    public Map<String, Object> worklist(String tenantId, String careManagerId, int page, int pageSize) throws SQLException {
        String where = "tenant_id=? AND do_not_contact=0 AND (enrollment_status IS NULL OR LOWER(enrollment_status)<>'deceased') AND (care_manager_id IS NULL OR care_manager_id=?)";
        long total;
        try (Connection connection = database.connection(); PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM golden_members WHERE " + where)) {
            statement.setString(1, tenantId);
            statement.setString(2, careManagerId);
            try (ResultSet result = statement.executeQuery()) { result.next(); total = result.getLong(1); }
        }
        String sql = "SELECT member_key, event_time_ms, payload FROM golden_members WHERE " + where
                + " ORDER BY open_gap_count DESC, CASE LOWER(risk_tier) WHEN 'high' THEN 0 WHEN 'medium' THEN 1 WHEN 'low' THEN 2 ELSE 3 END, CASE WHEN last_contact_ms IS NULL THEN 0 ELSE 1 END, last_contact_ms ASC, member_key ASC LIMIT ? OFFSET ?";
        List<Map<String, Object>> items = new ArrayList<>();
        try (Connection connection = database.connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            statement.setString(2, careManagerId);
            statement.setInt(3, pageSize);
            statement.setLong(4, (long) (page - 1) * pageSize);
            try (ResultSet result = statement.executeQuery()) { while (result.next()) items.add(memberView(result)); }
        }
        return page(items, page, pageSize, total);
    }

    public boolean memberExists(String tenantId, String memberKey) throws SQLException {
        try (Connection connection = database.connection(); PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM golden_members WHERE tenant_id=? AND member_key=?")) {
            statement.setString(1, tenantId);
            statement.setString(2, memberKey);
            try (ResultSet result = statement.executeQuery()) { return result.next(); }
        }
    }

    public Map<String, Object> createOutcome(String tenantId, Map<String, Object> input) throws SQLException {
        long now = System.currentTimeMillis();
        try (Connection connection = database.connection(); PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO outcomes(tenant_id, member_key, care_manager_id, outcome, occurred_at_ms, details) VALUES (?, ?, ?, ?, ?, ?)")) {
            statement.setString(1, tenantId);
            statement.setString(2, input.get("member_key").toString());
            statement.setString(3, input.get("care_manager_id").toString());
            statement.setString(4, input.get("outcome").toString());
            statement.setLong(5, now);
            statement.setString(6, mapper.writeValueAsString(input.getOrDefault("details", Map.of())));
            statement.executeUpdate();
        } catch (Exception exception) {
            throw new SQLException("outcome insert failed", exception);
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("member_key", input.get("member_key"));
        response.put("care_manager_id", input.get("care_manager_id"));
        response.put("outcome", input.get("outcome"));
        response.put("occurred_at", Instant.ofEpochMilli(now).toString());
        return response;
    }

    public List<Map<String, Object>> outcomes(String tenantId, String memberKey) throws SQLException {
        String sql = "SELECT member_key, care_manager_id, outcome, occurred_at_ms FROM outcomes WHERE tenant_id=?"
                + (memberKey == null ? "" : " AND member_key=?") + " ORDER BY occurred_at_ms DESC LIMIT 100";
        List<Map<String, Object>> rows = new ArrayList<>();
        try (Connection connection = database.connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            if (memberKey != null) statement.setString(2, memberKey);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    rows.add(Map.of("member_key", result.getString(1), "care_manager_id", result.getString(2),
                            "outcome", result.getString(3), "occurred_at", Instant.ofEpochMilli(result.getLong(4)).toString()));
                }
            }
        }
        return rows;
    }

    public Map<String, Object> status(String tenantId) throws SQLException {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("members", count("SELECT COUNT(*) FROM golden_members WHERE tenant_id=?", tenantId));
        result.put("claims", count("SELECT COUNT(*) FROM claim_events WHERE tenant_id=?", tenantId));
        result.put("outcomes", count("SELECT COUNT(*) FROM outcomes WHERE tenant_id=?", tenantId));
        try (Connection connection = database.connection(); PreparedStatement statement = connection.prepareStatement(
                "SELECT source, accepted, duplicates, rejected, completed_at_ms FROM ingest_runs WHERE tenant_id=? ORDER BY completed_at_ms DESC LIMIT 1")) {
            statement.setString(1, tenantId);
            try (ResultSet row = statement.executeQuery()) {
                if (row.next()) {
                    result.put("last_run_source", row.getString("source"));
                    result.put("last_run_accepted", row.getInt("accepted"));
                    result.put("last_run_duplicates", row.getInt("duplicates"));
                    result.put("last_run_rejected", row.getInt("rejected"));
                    result.put("last_run_at", Instant.ofEpochMilli(row.getLong("completed_at_ms")).toString());
                } else {
                    result.put("last_run_at", null);
                    result.put("last_run_source", null);
                    result.put("last_run_accepted", 0);
                    result.put("last_run_duplicates", 0);
                    result.put("last_run_rejected", 0);
                }
            }
        }
        return result;
    }

    /** CSV contains only the vendor-approved fields, one row per eligible member. */
    public String smsExportCsv(String tenantId) throws SQLException {
        StringBuilder csv = new StringBuilder("member_key,first_name,phone,preferred_language,message_code\n");
        String sql = "SELECT member_key, payload FROM golden_members WHERE tenant_id=? AND (enrollment_status IS NULL OR LOWER(TRIM(enrollment_status))<>'deceased') ORDER BY member_key";
        try (Connection connection = database.connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    Map<String, Object> member;
                    try { member = mapper.readValue(rows.getString("payload"), MAP_TYPE); }
                    catch (Exception exception) { continue; }
                    if (!smsContactAllowed(member)) continue;
                    String firstName = nonBlankText(member.get("first_name"));
                    String phone = nonBlankText(member.get("phone"));
                    String language = nonBlankText(member.get("preferred_language"));
                    if (firstName == null || phone == null || language == null) continue;
                    String messageCode = smsMessageCode(member);
                    if (messageCode == null) continue;
                    csv.append(csvCell(rows.getString("member_key"))).append(',')
                            .append(csvCell(firstName)).append(',')
                            .append(csvCell(phone)).append(',')
                            .append(csvCell(language)).append(',')
                            .append(csvCell(messageCode)).append('\n');
                }
            }
        }
        return csv.toString();
    }

    private long count(String sql, String tenantId) throws SQLException {
        try (Connection connection = database.connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            try (ResultSet result = statement.executeQuery()) { result.next(); return result.getLong(1); }
        }
    }

    private List<Map<String, Object>> readMembers(String sql, String tenantId, int pageSize, long offset) throws SQLException {
        List<Map<String, Object>> items = new ArrayList<>();
        try (Connection connection = database.connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, tenantId);
            statement.setInt(2, pageSize);
            statement.setLong(3, offset);
            try (ResultSet result = statement.executeQuery()) { while (result.next()) items.add(memberView(result)); }
        }
        return items;
    }

    private Map<String, Object> memberView(ResultSet row) throws SQLException {
        try {
            Map<String, Object> view = new LinkedHashMap<>(mapper.readValue(row.getString("payload"), MAP_TYPE));
            view.put("member_key", row.getString("member_key"));
            view.put("record_event_time", Instant.ofEpochMilli(row.getLong("event_time_ms")).toString());
            return view;
        } catch (Exception exception) {
            throw new SQLException("stored member payload is invalid", exception);
        }
    }

    private boolean sourceEventExists(Connection connection, String tenant, String source, String id, long eventTime) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT 1 FROM source_events WHERE tenant_id=? AND source=? AND source_record_id=? AND event_time_ms=?")) {
            statement.setString(1, tenant); statement.setString(2, source); statement.setString(3, id); statement.setLong(4, eventTime);
            try (ResultSet result = statement.executeQuery()) { return result.next(); }
        }
    }

    private boolean claimExists(Connection connection, String tenant, String source, String id) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT 1 FROM claim_events WHERE tenant_id=? AND source=? AND claim_id=?")) {
            statement.setString(1, tenant); statement.setString(2, source); statement.setString(3, id);
            try (ResultSet result = statement.executeQuery()) { return result.next(); }
        }
    }

    private Long currentEventTime(Connection connection, String tenant, String memberKey) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT event_time_ms FROM golden_members WHERE tenant_id=? AND member_key=?")) {
            statement.setString(1, tenant); statement.setString(2, memberKey);
            try (ResultSet result = statement.executeQuery()) { return result.next() ? result.getLong(1) : null; }
        }
    }

    private void insertGolden(Connection connection, String tenant, String key, long eventTime, String payload, Map<String, Object> record) throws SQLException {
        String sql = "INSERT INTO golden_members(tenant_id, member_key, event_time_ms, payload, search_text, care_manager_id, open_gap_count, risk_tier, last_contact_ms, preferred_language, appointment_within_14_days, do_not_contact, enrollment_status) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            bindGolden(statement, tenant, key, eventTime, payload, record);
            statement.executeUpdate();
        }
    }

    private void updateGolden(Connection connection, String tenant, String key, long eventTime, String payload, Map<String, Object> record) throws SQLException {
        String sql = "UPDATE golden_members SET event_time_ms=?, payload=?, search_text=?, care_manager_id=?, open_gap_count=?, risk_tier=?, last_contact_ms=?, preferred_language=?, appointment_within_14_days=?, do_not_contact=?, enrollment_status=? WHERE tenant_id=? AND member_key=?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, eventTime); statement.setString(2, payload); statement.setString(3, searchText(record));
            setNullable(statement, 4, string(record.get("care_manager_id")));
            statement.setInt(5, gapCount(record)); statement.setString(6, string(record.getOrDefault("risk_tier", "low")).toLowerCase(Locale.ROOT));
            Long contact = optionalTime(record.get("last_contact_at"));
            if (contact == null) statement.setNull(7, java.sql.Types.BIGINT); else statement.setLong(7, contact);
            setNullable(statement, 8, string(record.get("preferred_language")));
            statement.setInt(9, appointmentWithin14(record) ? 1 : 0); statement.setInt(10, doNotContact(record) ? 1 : 0);
            setNullable(statement, 11, string(record.get("enrollment_status"))); statement.setString(12, tenant); statement.setString(13, key);
            statement.executeUpdate();
        }
    }

    private void bindGolden(PreparedStatement statement, String tenant, String key, long eventTime, String payload, Map<String, Object> record) throws SQLException {
        statement.setString(1, tenant); statement.setString(2, key); statement.setLong(3, eventTime); statement.setString(4, payload);
        statement.setString(5, searchText(record)); setNullable(statement, 6, string(record.get("care_manager_id")));
        statement.setInt(7, gapCount(record)); statement.setString(8, string(record.getOrDefault("risk_tier", "low")).toLowerCase(Locale.ROOT));
        Long contact = optionalTime(record.get("last_contact_at"));
        if (contact == null) statement.setNull(9, java.sql.Types.BIGINT); else statement.setLong(9, contact);
        setNullable(statement, 10, string(record.get("preferred_language")));
        statement.setInt(11, appointmentWithin14(record) ? 1 : 0); statement.setInt(12, doNotContact(record) ? 1 : 0);
        setNullable(statement, 13, string(record.get("enrollment_status")));
    }

    private void insertRun(Connection connection, String tenant, String source, int accepted, int duplicates, int rejected) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("INSERT INTO ingest_runs(tenant_id, source, accepted, duplicates, rejected, completed_at_ms) VALUES (?, ?, ?, ?, ?, ?)")) {
            statement.setString(1, tenant); statement.setString(2, source); statement.setInt(3, accepted);
            statement.setInt(4, duplicates); statement.setInt(5, rejected); statement.setLong(6, System.currentTimeMillis()); statement.executeUpdate();
        }
    }

    private static void setNullable(PreparedStatement statement, int index, String value) throws SQLException {
        if (value == null) statement.setNull(index, java.sql.Types.VARCHAR); else statement.setString(index, value);
    }

    private static String string(Object value) { return value == null ? null : value.toString(); }

    private static String nonBlankText(Object value) {
        if (value == null) return null;
        String text = value.toString().trim();
        return text.isEmpty() ? null : text;
    }

    private static Object first(Map<?, ?> map, String... keys) {
        for (String key : keys) if (map.get(key) != null) return map.get(key);
        return null;
    }

    private String sourceRecordId(Map<String, Object> record) throws Exception {
        Object id = first(record, "source_record_id", "source_member_id", "record_id", "id");
        return id == null ? "row-" + sha256(mapper.writeValueAsString(record)) : id.toString();
    }

    public static String memberKey(Map<String, Object> record) throws Exception {
        Object explicit = record.get("member_key");
        if (explicit != null && !explicit.toString().isBlank()) return explicit.toString();
        String dob = string(first(record, "date_of_birth", "dob"));
        String first = string(record.get("first_name"));
        String last = string(record.get("last_name"));
        String fullName = string(record.get("name"));
        if ((first == null || first.isBlank()) && fullName != null) {
            String[] pieces = fullName.trim().split("\\s+", 2); first = pieces[0]; if (pieces.length > 1) last = pieces[1];
        }
        if (dob == null || first == null || first.isBlank()) throw new IllegalArgumentException("name and date_of_birth are required");
        first = first.trim().toLowerCase(Locale.ROOT);
        first = switch (first) { case "bob", "bobby" -> "robert"; case "bill" -> "william"; case "liz", "beth" -> "elizabeth"; default -> first; };
        String identity = first + "|" + (last == null ? "" : last.trim().toLowerCase(Locale.ROOT)) + "|" + dob.trim();
        return "syn-" + sha256(identity).substring(0, 24);
    }

    private long eventTime(Map<String, Object> record) {
        Object value = first(record, "event_time", "updated_at", "last_contact_at");
        return value == null ? 0L : parseTime(value);
    }

    private static Long optionalTime(Object value) {
        try { return value == null ? null : parseTime(value); } catch (RuntimeException exception) { return null; }
    }

    private static long parseTime(Object value) {
        if (value instanceof Number number) return number.longValue();
        String text = value.toString().trim();
        try { return Instant.parse(text).toEpochMilli(); }
        catch (DateTimeParseException ignored) {
            try { return OffsetDateTime.parse(text).toInstant().toEpochMilli(); }
            catch (DateTimeParseException ignoredAgain) { return LocalDate.parse(text).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli(); }
        }
    }

    private static String sha256(String value) throws Exception {
        byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder(); for (byte b : bytes) hex.append(String.format("%02x", b)); return hex.toString();
    }

    private static String searchText(Map<String, Object> record) {
        StringBuilder text = new StringBuilder();
        for (String key : List.of("member_key", "first_name", "last_name", "name", "date_of_birth", "dob")) {
            Object value = record.get(key); if (value != null) text.append(value).append(' ');
        }
        return text.toString().toLowerCase(Locale.ROOT).trim();
    }

    private static int gapCount(Map<String, Object> record) {
        Object gaps = first(record, "open_gaps", "care_gaps");
        if (gaps instanceof Number number) return Math.max(0, number.intValue());
        if (gaps instanceof List<?> list) return list.size();
        return 0;
    }

    private static boolean appointmentWithin14(Map<String, Object> record) {
        Object explicit = record.get("appointment_within_14_days");
        if (explicit instanceof Boolean flag) return flag;
        return Boolean.TRUE.equals(record.get("has_appointment_within_14_days"));
    }

    @SuppressWarnings("unchecked")
    private static boolean doNotContact(Map<String, Object> record) {
        Object prefs = record.get("contact_prefs");
        return prefs instanceof Map<?, ?> map && Boolean.TRUE.equals(((Map<String, Object>) map).get("do_not_contact"));
    }

    private static boolean smsContactAllowed(Map<String, Object> record) {
        Object value = record.get("contact_prefs");
        if (!(value instanceof Map<?, ?> prefs)) return false;
        // Fail closed: only an explicit false is eligible. Missing/malformed consent data is suppressed.
        return Boolean.FALSE.equals(prefs.get("do_not_contact"));
    }

    private static String smsMessageCode(Map<String, Object> record) {
        Object value = first(record, "open_gaps", "care_gaps", "open_measures", "measure_gaps");
        List<?> gaps = value instanceof List<?> list ? list : value instanceof String text ? List.of(text) : List.of();
        java.util.Set<String> measures = new java.util.TreeSet<>();
        for (Object gap : gaps) {
            if (gap instanceof Map<?, ?> map) {
                Object status = map.get("status");
                if (Boolean.FALSE.equals(map.get("is_open")) || map.get("closed_at") != null
                        || status != null && List.of("closed", "completed", "met", "satisfied").contains(status.toString().trim().toLowerCase(Locale.ROOT))) continue;
                Object code = first(map, "measure_code", "code", "measure");
                if (code != null) addSmsMeasure(measures, code.toString());
            } else if (gap != null) {
                addSmsMeasure(measures, gap.toString());
            }
        }
        if (measures.isEmpty()) return null;
        if (measures.contains("GSD") && measures.contains("EED")) return "GSD_EED";
        return measures.contains("GSD") ? "GSD" : "EED";
    }

    private static void addSmsMeasure(java.util.Set<String> measures, String value) {
        String normalized = value.trim().toUpperCase(Locale.ROOT);
        if (normalized.matches(".*\\bGSD\\b.*")) measures.add("GSD");
        if (normalized.matches(".*\\bEED\\b.*")) measures.add("EED");
    }

    private static String csvCell(String value) {
        return "\"" + value.replace("\"", "\"\"").replace("\r", "").replace("\n", "") + "\"";
    }

    private static Map<String, Object> page(List<Map<String, Object>> items, int page, int pageSize, long total) {
        Map<String, Object> response = new LinkedHashMap<>(); response.put("items", items); response.put("page", page);
        response.put("page_size", pageSize); response.put("total", total); return response;
    }
}
