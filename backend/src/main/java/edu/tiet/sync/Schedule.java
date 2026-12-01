package edu.tiet.sync;

import static edu.tiet.sync.Web.*;

import edu.tiet.sync.Web.Req;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class Schedule {
    static final List<String> DAYS = List.of("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday");
    static final List<String> SLOTS = List.of("8:00-8:50", "8:50-9:40", "9:40-10:30", "10:30-11:20", "11:20-12:10",
        "12:10-1:00", "1:00-1:50", "1:50-2:40", "2:40-3:30", "3:30-4:20", "4:20-5:10", "5:10-6:00", "6:00-6:50");
    static final String ORDER = "WHERE \"ownerId\" = ? ORDER BY day ASC, \"periodIndex\" ASC";
    static final String CELL = "WHERE \"ownerId\" = ? AND day = ? AND \"periodIndex\" = ?";
    private static final DateTimeFormatter HOURS = DateTimeFormatter.ofPattern("HH:mm");
    private final Web web;
    private final Database db;

    Schedule(Web web) {
        this.web = web;
        db = web.db;
    }

    void routes() {
        for (String base : List.of("/api/timetable", "/api")) {
            web.auth("GET", base + "/me", r -> timetable(r.id()));
            web.auth("PUT", base + "/me/cell", this::editCell);
            web.auth("DELETE", base + "/me/cell/:id", r -> deleteCell(r, true));
            web.auth("POST", base + "/me/import", this::importCells);
            web.auth("GET", base + "/professors/:id/timetable", this::professorTimetable);
            web.auth("GET", base + "/professors/:id/availability", this::availability);
            web.auth("GET", base + "/timetables/:ownerId", this::ownerTimetable);
            web.auth("POST", base + "/timetables/entry", this::addCell);
            web.auth("DELETE", base + "/timetables/entry/:id", r -> deleteCell(r, false));
            web.auth("POST", base + "/timetables/bulk", this::bulk);
            for (String group : List.of("office-hours", "blocked-dates")) {
                boolean office = group.equals("office-hours");
                web.route("POST", base + "/" + group, r -> createAvailability(r, office), "PROFESSOR", "ADMIN");
                web.route("PUT", base + "/" + group + "/:id", r -> editAvailability(r, office, false), "PROFESSOR", "ADMIN");
                web.route("DELETE", base + "/" + group + "/:id", r -> editAvailability(r, office, true), "PROFESSOR", "ADMIN");
            }
        }
    }

    static int day(Object value) {
        if (value instanceof String s) return DAYS.indexOf(s);
        if (value instanceof Number n && n.doubleValue() == n.intValue()) return n.intValue();
        return -1;
    }

    static String dayName(int day) { return day >= 0 && day < DAYS.size() ? DAYS.get(day) : "Monday"; }
    static String slot(int period) { return period >= 0 && period < SLOTS.size() ? SLOTS.get(period) : SLOTS.getFirst(); }

    static String time(String slot, boolean end) {
        int index = SLOTS.indexOf(slot);
        return index < 0 ? (end ? "09:50" : "09:00")
            : LocalTime.of(8, 0).plusMinutes(50L * (index + (end ? 1 : 0))).format(HOURS);
    }

    static int period(Object value) {
        try { return Directories.parseInt(str(value)); }
        catch (RuntimeException error) { return Integer.MIN_VALUE; }
    }

    static Map<String, Object> format(Map<String, Object> row) {
        var formatted = new java.util.LinkedHashMap<>(row);
        String name = or(row.get("dayName"), dayName(day(row.get("day"))));
        formatted.putAll(map("day", name, "dayName", name, "dayIndex", day(row.get("day"))));
        return formatted;
    }

    List<Map<String, Object>> entries(String id) { return db.list("TimetableEntry", ORDER, id); }

    private Object timetable(String user) {
        return map("ownerId", user, "timeSlots", SLOTS, "entries", formatted(entries(user)));
    }

    private List<Map<String, Object>> formatted(List<Map<String, Object>> rows) { return rows.stream().map(Schedule::format).toList(); }

    private Object editCell(Req r) {
        var body = r.body();
        for (String key : List.of("id", "ownerId", "timeSlot", "color")) string(body, key, true, 0, "");
        for (String key : List.of("roomId", "roomName", "professorName")) if (body.get(key) != null) string(body, key, true, 0, "");
        string(body, "subject", false, 1, "Subject name required");
        for (String key : List.of("day", "periodIndex")) {
            if (!(body.get(key) instanceof Number || body.get(key) instanceof String)) {
                throw validation(key, "Invalid input", "code", "invalid_union", "errors", List.of());
            }
        }
        int day = day(body.get("day"));
        int period = period(body.get("periodIndex"));
        require(day >= 0 && day < DAYS.size() && period >= 0 && period < SLOTS.size(), 400, "Invalid day or period");
        String id = s(body, "id");
        try {
            return db.write(() -> {
                var fields = fields(r.id(), day, period, body, null);
                if (truth(id)) {
                    var existing = db.get("TimetableEntry", id);
                    require(existing != null, 404, "Timetable cell not found");
                    require(eq(existing.get("ownerId"), r.id()), 403, "Forbidden");
                    return format(db.update("TimetableEntry", id, fields));
                }
                var existing = db.first("TimetableEntry", CELL, r.id(), day, period);
                return format(existing == null ? db.insert("TimetableEntry", fields)
                    : db.update("TimetableEntry", existing.get("id"), pick(fields, "subject", "roomId", "roomName", "professorName", "color")));
            });
        } catch (ApiError error) {
            throw error;
        } catch (Exception error) {
            throw error(500, "Failed to save timetable cell");
        }
    }

    private Object deleteCell(Req r, boolean modern) {
        var entry = db.get("TimetableEntry", r.p("id"));
        require(entry != null, 404, "Timetable entry not found");
        require(r.admin() || eq(entry.get("ownerId"), r.id()), 403,
            modern ? "Not authorized to delete this timetable entry" : "Not authorized");
        db.delete("TimetableEntry", r.p("id"));
        return modern ? success("Timetable cell removed") : success();
    }

    private Object importCells(Req r) {
        var body = r.body();
        List<?> input = array(body.get("entries"));
        if (!(body.get("entries") instanceof List) && body.get("csvData") instanceof String csv) {
            var parsed = new ArrayList<Map<String, Object>>();
            for (String line : csv.strip().split("\\R")) {
                String[] parts = line.split(",", -1);
                if (parts.length < 3) continue;
                int day = day(parts[0].strip());
                int period = period(parts[1].strip());
                if (day >= 0 && period != Integer.MIN_VALUE) {
                    parsed.add(map("day", day, "periodIndex", period, "subject", parts[2].strip(), "roomName", parts.length > 3 ? parts[3].strip() : ""));
                }
            }
            input = parsed;
        }
        try {
            var created = replace(r.id(), input, null);
            return map("success", true, "count", created.size(), "entries", formatted(created));
        } catch (Exception error) {
            throw error(500, "Failed to import timetable");
        }
    }

    List<Map<String, Object>> replace(String owner, List<?> input, String subjectDefault) {
        return db.write(() -> {
            db.execute("DELETE FROM \"TimetableEntry\" WHERE \"ownerId\" = ?", owner);
            var created = new ArrayList<Map<String, Object>>();
            for (Object item : input) {
                var body = object(item);
                int day = Math.max(0, day(body.get("day")));
                int period = period(subjectDefault == null ? body.get("periodIndex") : or(body.get("periodIndex"), "0"));
                if (period == Integer.MIN_VALUE) throw new IllegalArgumentException("Invalid period index");
                created.add(db.insert("TimetableEntry", fields(owner, day, period, body, subjectDefault)));
            }
            return created;
        });
    }

    private Map<String, Object> fields(String owner, int day, int period, Map<String, Object> body, String subjectDefault) {
        return map("ownerId", owner, "day", day, "dayName", dayName(day), "periodIndex", period,
            "timeSlot", slot(period), "subject", subjectDefault == null ? body.get("subject") : or(body.get("subject"), subjectDefault),
            "roomId", or(body.get("roomId"), null), "roomName", or(body.get("roomName"), null),
            "professorName", or(body.get("professorName"), null), "color", or(body.get("color"), "#640000"));
    }

    private Object ownerTimetable(Req r) {
        String id = r.p("ownerId");
        var owner = db.get("User", id);
        require(owner != null, 404, "User not found");
        require(r.admin() || r.id().equals(id) || eq(owner.get("role"), "PROFESSOR"), 403, "Student timetables are private.");
        return timetable(id);
    }

    private Object professorTimetable(Req r) {
        String id = r.p("id");
        var owner = db.get("User", id);
        require(owner != null && eq(owner.get("role"), "PROFESSOR"), 404, "Professor not found");
        return map("professorId", id, "professorName", owner.get("name"),
            "entries", formatted(db.list("TimetableEntry", "WHERE \"ownerId\" = ?", id)));
    }

    private String entryOwner(Req r) { return r.admin() ? or(r.body().get("ownerId"), r.id()) : r.id(); }

    private Object addCell(Req r) {
        var body = r.body();
        int day = Math.max(0, day(body.get("day")));
        int period = period(or(body.get("periodIndex"), "0"));
        require(period != Integer.MIN_VALUE, 500, "Failed to save timetable cell");
        return format(db.insert("TimetableEntry", fields(entryOwner(r), day, period, body, "Academic Class")));
    }

    private Object bulk(Req r) {
        var input = r.body().get("entries");
        require(input instanceof List, 400, "ownerId and entries required");
        return formatted(replace(entryOwner(r), array(input), "Class"));
    }

    private Object createAvailability(Req r, boolean office) {
        var body = r.body();
        var data = map();
        if (office) {
            if (!(body.get("day") instanceof Number || body.get("day") instanceof String)) {
                throw validation("day", "Invalid input", "code", "invalid_union", "errors", List.of());
            }
            int day = Math.max(0, day(body.get("day")));
            data.putAll(map("day", day, "dayName", dayName(day), "startTime", string(body, "startTime", false, 0, ""),
                "endTime", string(body, "endTime", false, 0, ""), "isAvailable", body.getOrDefault("isAvailable", true)));
            if (!(data.get("isAvailable") instanceof Boolean)) throw invalidType("isAvailable", "boolean", body);
        } else {
            data.putAll(map("date", string(body, "date", false, 0, ""), "reason", string(body, "reason", false, 1, "Reason required")));
        }
        return db.write(() -> {
            var profile = web.accounts.professorProfile(r.id());
            require(profile != null, 403, "Professor profile required");
            data.put("professorId", profile.get("id"));
            return r.status(201, db.insert(office ? "OfficeHour" : "BlockedDate", data));
        });
    }

    private Object editAvailability(Req r, boolean office, boolean delete) {
        String table = office ? "OfficeHour" : "BlockedDate";
        return db.write(() -> {
            var row = db.get(table, r.p("id"));
            require(row != null, 404, (office ? "Office hour" : "Blocked date") + " not found");
            var profile = db.get("ProfessorProfile", row.get("professorId"));
            require(r.admin() || profile != null && eq(profile.get("userId"), r.id()), 403, "Forbidden");
            if (delete) {
                db.delete(table, r.p("id"));
                return success(office ? "Office hour deleted" : "Blocked date removed");
            }
            var body = r.body();
            var fields = office ? pick(body, "isAvailable") : map();
            for (String key : office ? List.of("startTime", "endTime") : List.of("date", "reason")) {
                if (truth(body.get(key))) fields.put(key, body.get(key));
            }
            int day = day(body.get("day"));
            if (office && day >= 0) fields.putAll(map("day", day, "dayName", dayName(day)));
            return db.update(table, r.p("id"), fields);
        });
    }

    private Object availability(Req r) {
        String id = r.p("id");
        String date = r.q("date");
        require(truth(date), 400, "Query parameter date (YYYY-MM-DD) is required");
        var professor = db.get("User", id);
        require(professor != null && eq(professor.get("role"), "PROFESSOR"), 404, "Professor not found");
        int day;
        try { day = LocalDate.parse(date).getDayOfWeek().getValue() - 1; }
        catch (Exception invalid) { throw error(500, "Failed to compute availability"); }
        var profile = web.accounts.professorProfile(id);
        var hours = profile == null ? List.<Map<String, Object>>of() : db.list("OfficeHour", "WHERE \"professorId\" = ? AND day = ?", profile.get("id"), day);
        var blocked = profile == null ? null : db.first("BlockedDate", "WHERE \"professorId\" = ? AND date = ?", profile.get("id"), date);
        var classes = db.list("TimetableEntry", "WHERE \"ownerId\" = ? AND day = ?", id, day);
        var meetings = db.list("MeetingRequest", "WHERE \"professorId\" = ? AND date = ? AND status = 'ACCEPTED'", id, date);
        var slots = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < SLOTS.size(); i++) {
            int period = i;
            String slot = SLOTS.get(i);
            var scheduled = classes.stream().filter(row -> eq(row.get("periodIndex"), period)).findFirst().orElse(null);
            String reason;
            boolean busy = true;
            if (blocked != null) reason = "Professor Blocked: " + blocked.get("reason");
            else if (scheduled != null) reason = "Class: " + or(scheduled.get("subject"), "Lecture");
            else if (meetings.stream().anyMatch(row -> eq(row.get("timeSlot"), slot))) reason = "Accepted Student Consultation";
            else {
                reason = hours.isEmpty() ? "Available for Booking" : "Office hours / available for booking";
                busy = false;
            }
            slots.add(map("periodIndex", i, "timeSlot", slot, "status", busy ? "BUSY" : "FREE", "reason", reason));
        }
        var response = map("professorId", id, "date", date, "dayName", dayName(day), "isBlocked", blocked != null,
            "slots", slots, "officeHours", hours);
        if (blocked != null) response.put("blockReason", blocked.get("reason"));
        return response;
    }
}
