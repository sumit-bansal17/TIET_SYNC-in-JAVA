package edu.tiet.sync;

import static edu.tiet.sync.Web.*;

import edu.tiet.sync.Web.Req;

import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

final class Operations {
    private final Web web;
    private final Database db;

    Operations(Web web) {
        this.web = web;
        db = web.db;
    }

    void routes() {
        web.auth("GET", "/api/notifications", this::notifications);
        web.auth("GET", "/api/notifications/:userId", this::notifications);
        web.auth("PATCH", "/api/notifications/:id/read", r -> {
            int count = db.execute("UPDATE \"Notification\" SET \"isRead\" = true WHERE id = ? AND \"userId\" = ?", r.p("id"), r.id());
            require(count != 0, 404, "Notification not found");
            return success();
        });
        web.auth("POST", "/api/notifications/read-all", this::readAll);
        web.auth("POST", "/api/notifications/:userId/read-all", this::readAll);
        web.route("GET", "/api/resources", this::resources);
        web.route("POST", "/api/resources", this::createResource, "PROFESSOR", "ADMIN");
        web.route("DELETE", "/api/resources/:id", this::deleteResource, "PROFESSOR", "ADMIN");
        web.route("GET", "/api/dashboard/student", this::studentDashboard, "STUDENT");
        web.route("GET", "/api/dashboard/professor", this::professorDashboard, "PROFESSOR");
        web.route("GET", "/api/dashboard/admin", this::adminDashboard, "ADMIN");
    }

    private Object notifications(Req r) {
        require(r.p("userId") == null || r.id().equals(r.p("userId")), 403, "Forbidden");
        return db.list("Notification", "WHERE \"userId\" = ? ORDER BY \"createdAt\" DESC", r.id()).stream().map(row -> {
            var response = pick(row, "id", "userId", "title", "message", "isRead", "link", "createdAt");
            response.put("is_read", row.get("isRead"));
            return response;
        }).toList();
    }

    private Object readAll(Req r) {
        require(r.p("userId") == null || r.id().equals(r.p("userId")), 403, "Forbidden");
        db.execute("UPDATE \"Notification\" SET \"isRead\" = true WHERE \"userId\" = ?", r.id());
        return success();
    }

    private Object resources(Req r) {
        var parts = new ArrayList<String>();
        var args = new ArrayList<Object>();
        if (truth(r.q("search"))) {
            parts.add("(title LIKE ? OR category LIKE ?)");
            for (int i = 0; i < 2; i++) args.add("%" + r.q("search") + "%");
        }
        if (filter(r.q("category"))) {
            parts.add("category LIKE ?");
            args.add("%" + r.q("category") + "%");
        }
        return db.list("Resource", (parts.isEmpty() ? "" : "WHERE " + String.join(" AND ", parts))
            + " ORDER BY \"createdAt\" DESC", args.toArray()).stream().map(this::resource).toList();
    }

    private Object createResource(Req r) {
        var body = r.body();
        String title = string(body, "title", false, 2, "Resource title required");
        String category = string(body, "category", true, 0, "");
        String url = body.get("url") == null ? null : string(body, "url", true, 0, "");
        String fileUrl = body.get("fileUrl") == null ? null : string(body, "fileUrl", true, 0, "");
        if (url != null && !url(url)) throw validation("url", "Invalid URL", "origin", "string", "code", "invalid_format", "format", "url");
        var saved = db.insert("Resource", map("title", title, "category", or(category, "General"), "url", or(url, null),
            "fileUrl", or(fileUrl, null), "uploadedById", r.id()));
        return r.status(201, resource(saved));
    }

    private Map<String, Object> resource(Map<String, Object> row) {
        var uploader = db.get("User", row.get("uploadedById"));
        row.put("uploadedBy", uploader == null ? null : pick(uploader, "id", "name", "role"));
        return row;
    }

    private Object deleteResource(Req r) {
        var row = db.get("Resource", r.p("id"));
        require(row != null, 404, "Resource not found");
        require(r.admin() || r.id().equals(row.get("uploadedById")), 403, "Forbidden");
        db.delete("Resource", r.p("id"));
        return success("Resource removed");
    }

    private Object studentDashboard(Req r) {
        var date = web.config.now().atOffset(ZoneOffset.UTC).toLocalDate();
        int day = date.getDayOfWeek().getValue() - 1;
        var classes = classes(r, day);
        var tasks = db.list("Task", "WHERE \"userId\" = ? AND done = false ORDER BY \"createdAt\" DESC LIMIT 5", r.id()).stream()
            .map(t -> map("id", t.get("id"), "label", t.get("title"), "sub", or(t.get("dueDate"), "Academic Work"),
                "category", t.get("category"), "done", t.get("done"))).toList();
        var requests = db.list("MeetingRequest", "WHERE \"studentId\" = ? ORDER BY \"createdAt\" DESC LIMIT 5", r.id()).stream()
            .map(row -> withUser(row, "professor")).toList();
        return map("dayName", Schedule.dayName(day), "date", date.toString(), "todayClasses", classes, "nextClass", first(classes),
            "pendingTasks", tasks, "activeRequests", requests, "recentActivity", recent(r.id()));
    }

    private Object professorDashboard(Req r) {
        var date = web.config.now().atOffset(ZoneOffset.UTC).toLocalDate();
        int day = date.getDayOfWeek().getValue() - 1;
        var meetings = db.list("MeetingRequest", "WHERE \"professorId\" = ? AND date = ? AND status = 'ACCEPTED' ORDER BY \"timeSlot\" ASC", r.id(), date.toString())
            .stream().map(row -> withUser(row, "student")).toList();
        long pending = db.number("SELECT count(*) FROM \"MeetingRequest\" WHERE \"professorId\" = ? AND status = 'PENDING'", r.id());
        return map("dayName", Schedule.dayName(day), "date", date.toString(), "todayClasses", classes(r, day), "todayMeetings", meetings,
            "pendingRequestsCount", pending, "recentNotifications", recent(r.id()));
    }

    private Object adminDashboard(Req r) {
        var statuses = map("pending", 0, "accepted", 0, "rejected", 0, "cancelled", 0, "reschedule_proposed", 0);
        db.query("SELECT status, COUNT(*) AS total FROM \"MeetingRequest\" GROUP BY status")
            .forEach(row -> statuses.put(s(row, "status").toLowerCase(Locale.ROOT), row.get("total")));
        return map("totals", map("students", active("STUDENT"), "professors", active("PROFESSOR"),
            "classrooms", db.number("SELECT COUNT(*) FROM \"Classroom\""), "departments", db.number("SELECT COUNT(*) FROM \"Department\"")),
            "requestsByStatus", statuses, "recentAuditLogs", db.list("AuditLog", "ORDER BY \"createdAt\" DESC LIMIT 10"));
    }

    private long active(String role) { return db.number("SELECT COUNT(*) FROM \"User\" WHERE role = ? AND status = 'ACTIVE'", role); }

    private List<Map<String, Object>> classes(Req r, int day) {
        return db.list("TimetableEntry", "WHERE \"ownerId\" = ? AND day = ? ORDER BY \"periodIndex\" ASC", r.id(), day);
    }

    private List<Map<String, Object>> recent(String user) {
        return db.list("Notification", "WHERE \"userId\" = ? ORDER BY \"createdAt\" DESC LIMIT 5", user);
    }

    private Map<String, Object> withUser(Map<String, Object> row, String relation) {
        var user = db.get("User", row.get(relation + "Id"));
        if (user != null) user.remove("passwordHash");
        row.put(relation, user);
        return row;
    }
}
