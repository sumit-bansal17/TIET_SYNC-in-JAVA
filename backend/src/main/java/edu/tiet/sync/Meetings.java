package edu.tiet.sync;

import static edu.tiet.sync.Web.*;

import edu.tiet.sync.Web.Req;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

final class Meetings {
    static final String TABLE = "MeetingRequest";
    private static final String ENTITY = "MeetingRequest";
    private static final String DATE_SLOT = "\"professorId\" = ? AND date = ? AND \"timeSlot\" IS NOT DISTINCT FROM ? AND status = 'ACCEPTED'";
    private static final Set<String> ATTACHMENTS = Set.of(".pdf", ".doc", ".docx", ".ppt", ".pptx", ".png", ".jpg", ".jpeg");
    private final Web web;
    private final Database db;
    private final Storage storage;

    record Conflict(String type, String reason) {
        Map<String, Object> response() { return map("hasConflict", true, "type", type, "reason", reason); }
    }

    record Change(Map<String, Object> row, Object recipient, String title, String message, String action, String details, boolean professorActor) {}

    Meetings(Web web, Storage storage) {
        this.web = web;
        db = web.db;
        this.storage = storage;
    }

    void routes() {
        String base = "/api/requests";
        web.auth("GET", base + "/check-conflict", this::check);
        web.auth("GET", base, r -> list(r, ""));
        web.auth("GET", base + "/mine", r -> list(r, "studentId"));
        web.route("GET", base + "/incoming", r -> list(r, "professorId"), "PROFESSOR", "ADMIN");
        web.route("POST", base, this::create, "STUDENT", "ADMIN");
        web.route("PATCH", base + "/:id/accept", r -> change(r, this::accept, "Failed to accept request"), "PROFESSOR", "ADMIN");
        web.route("PATCH", base + "/:id/reject", r -> change(r, this::reject, "Failed to reject request"), "PROFESSOR", "ADMIN");
        web.route("PATCH", base + "/:id/suggest-time", r -> change(r, this::suggest, "Failed to propose reschedule"), "PROFESSOR", "ADMIN");
        web.auth("PATCH", base + "/:id/respond-reschedule", r -> change(r, this::respond, "Failed to respond to reschedule"));
        web.auth("PATCH", base + "/:id/reschedule", r -> change(r, this::reschedule, "Failed to reschedule request"));
        web.auth("PATCH", base + "/:id/cancel", r -> change(r, this::cancel, "Failed to cancel request"));
        web.auth("GET", base + "/:id/attachment", this::download);
        web.auth("PATCH", base + "/:id", r -> change(r, this::reschedule, "Failed to reschedule request"));
    }

    private Object list(Req r, String column) {
        var terms = new ArrayList<String>();
        var args = new ArrayList<Object>();
        if (!column.isEmpty() || !r.admin()) {
            String field = !column.isEmpty() ? column : r.role().equals("PROFESSOR") ? "professorId" : "studentId";
            terms.add(Database.quote(field) + " = ?");
            args.add(r.id());
        } else if (truth(r.q("userId"))) {
            String user = r.q("userId");
            switch (or(r.q("role"), "")) {
                case "student" -> terms.add("\"studentId\" = ?");
                case "professor" -> terms.add("\"professorId\" = ?");
                default -> {
                    terms.add("(\"studentId\" = ? OR \"professorId\" = ?)");
                    args.add(user);
                }
            }
            args.add(user);
        }
        String status = r.q("status");
        if (truth(status) && !status.equals("all")) {
            terms.add("status = ?");
            args.add(status.toUpperCase(Locale.ROOT));
        }
        return db.list(TABLE, (terms.isEmpty() ? "" : "WHERE " + String.join(" AND ", terms)) + " ORDER BY \"createdAt\" DESC",
            args.toArray()).stream().map(this::format).toList();
    }

    private Map<String, Object> format(Map<String, Object> row) {
        var response = pick(row, "id", "studentId", "professorId", "date", "timeSlot", "startTime", "endTime", "reason",
            "meetingType", "attachmentUrl", "attachmentName", "attachmentSize", "professorRemark", "proposedDate",
            "proposedSlot", "createdAt", "updatedAt");
        var profile = web.accounts.studentProfile(row.get("studentId"));
        response.putAll(map("studentName", name(row, "student", "Student"), "studentRoll", profile == null ? "" : or(profile.get("rollNo"), ""),
            "studentBranch", profile == null ? "" : or(profile.get("branch"), ""), "professorName", name(row, "professor", "Faculty Member"),
            "timeSlot", or(row.get("timeSlot"), row.get("startTime") + "-" + row.get("endTime")), "status", s(row, "status").toLowerCase(Locale.ROOT),
            "rawStatus", row.get("status"), "type", switch (s(row, "meetingType")) {
                case "DOUBT" -> "Doubt";
                case "PROJECT" -> "Project discussion";
                case "GUIDANCE" -> "Guidance";
                default -> "Other";
            }));
        return response;
    }

    private Object check(Req r) {
        String professor = r.q("professorId");
        String date = r.q("date");
        String slot = r.q("timeSlot");
        require(truth(professor) && validDate(date) && validSlot(slot), 400, "professorId, date, and timeSlot required");
        var conflict = conflict(professor, r.admin() ? r.q("studentId") : r.id(), date, slot);
        return conflict == null ? map("hasConflict", false) : conflict.response();
    }

    private Object create(Req r) {
        var body = r.body();
        var file = r.file("attachment");
        if (file != null) {
            require(ATTACHMENTS.contains(Storage.extension(file.getOriginalFilename()).toLowerCase(Locale.ROOT)), 400,
                "Invalid file type. Allowed formats: PDF, DOC, DOCX, PPT, PPTX, PNG, JPG");
        }
        String student = r.admin() ? or(body.get("studentId"), r.id()) : r.id();
        String date = s(body, "date");
        String slot = s(body, "timeSlot");
        String professor = s(body, "professorId");
        String reason = s(body, "reason");
        require(body.get("professorId") instanceof String && truth(professor) && validDate(body.get("date")) && validSlot(body.get("timeSlot"))
            && body.get("reason") instanceof String && !reason.isBlank(), 400,
            "Missing mandatory fields: studentId, professorId, date, timeSlot, and reason are required.");
        Storage.Saved saved = null;
        Map<String, Object> row;
        try {
            var preliminary = conflict(professor, student, date, slot);
            if (preliminary != null) throw new ApiError(409, map("error", preliminary.reason(), "conflictType", preliminary.type()));
            if (file != null) saved = storage.save(file, "attachments");
            String type = body.get("type") instanceof String t ? t.toUpperCase(Locale.ROOT) : "";
            var data = when(date, slot);
            data.putAll(map("studentId", student, "professorId", professor, "reason", reason,
                "meetingType", type.contains("PROJECT") ? "PROJECT" : type.contains("GUIDANCE") ? "GUIDANCE" : type.contains("OTHER") ? "OTHER" : "DOUBT",
                "attachmentUrl", saved == null ? null : saved.url(), "attachmentName", file == null ? null : Storage.name(file.getOriginalFilename()),
                "attachmentSize", file == null ? 0 : Workspace.megabytes(file.getSize()), "status", "PENDING"));
            row = db.write(() -> {
                var current = conflict(professor, student, date, slot);
                if (current != null) throw new ApiError(409, map("error", current.reason(), "conflictType", current.type()));
                return db.insert(TABLE, data);
            });
        } catch (Exception error) {
            if (saved != null) storage.delete(saved.key());
            if (error instanceof ApiError api) throw api;
            LOG.warn("Meeting submission failed", error);
            throw error(500, "Server error while submitting request");
        }
        String studentName = name(row, "student", "Student");
        String professorName = name(row, "professor", "Faculty Member");
        web.notify(professor, "REQUEST", "New Meeting Request",
            studentName + " requested a consultation on " + date + " (" + slot + ") regarding: \"" + reason.substring(0, Math.min(45, reason.length())) + "...\"", "/requests");
        web.audit(map("id", student, "name", studentName, "role", "STUDENT"), "REQUEST_SUBMITTED", ENTITY, row.get("id"),
            "Meeting requested with " + professorName + " for " + date + " at " + slot);
        return r.status(201, format(row));
    }

    private Object change(Req r, Function<Req, Change> action, String failure) {
        r.body();
        try {
            Change result = db.write(() -> action.apply(r));
            web.notify(result.recipient(), "REQUEST", result.title(), result.message(), "/requests");
            if (result.professorActor()) {
                var actor = pick(r.user, "id", "name");
                actor.put("role", "PROFESSOR");
                web.audit(actor, result.action(), ENTITY, r.p("id"), result.details());
            } else {
                web.audit(r, result.action(), ENTITY, r.p("id"), result.details());
            }
            return format(result.row());
        } catch (ApiError error) {
            throw error;
        } catch (Exception error) {
            LOG.warn(failure, error);
            throw error(500, failure);
        }
    }

    private Change accept(Req r) {
        var row = existing(r, "professorId", "Only the addressed professor can accept this request");
        transition(s(row, "status"), "ACCEPTED");
        var booked = db.first(TABLE, "WHERE " + DATE_SLOT + " AND id <> ?", row.get("professorId"), row.get("date"), row.get("timeSlot"), r.p("id"));
        require(booked == null, 409, "This slot has already been booked by another student.");
        var updated = db.update(TABLE, r.p("id"), map("status", "ACCEPTED", "professorRemark", or(r.body().get("professorRemark"), "Approved by faculty member.")));
        return new Change(updated, row.get("studentId"), "Meeting Accepted",
            name(row, "professor", "Faculty Member") + " accepted your consultation request for " + row.get("date") + " (" + row.get("timeSlot") + ").",
            "REQUEST_ACCEPTED", "Accepted request #" + r.p("id") + " from " + name(row, "student", "Student") + " for "
                + row.get("date") + " at " + row.get("timeSlot"), true);
    }

    private Change reject(Req r) {
        var row = existing(r, "professorId", "Forbidden");
        transition(s(row, "status"), "REJECTED");
        Object remark = r.body().get("remark");
        var updated = db.update(TABLE, r.p("id"), map("status", "REJECTED", "professorRemark",
            or(remark, or(r.body().get("professorRemark"), "Declined by professor"))));
        return new Change(updated, row.get("studentId"), "Meeting Declined", name(row, "professor", "Faculty Member") +
            " declined your consultation request. Remark: " + or(remark, "Not available"), "REQUEST_REJECTED",
            "Declined request #" + r.p("id") + " with remark: " + or(remark, "No remark"), true);
    }

    private Change suggest(Req r) {
        var body = r.body();
        String date = s(body, "proposedDate");
        String slot = s(body, "proposedSlot");
        require(validDate(body.get("proposedDate")) && validSlot(body.get("proposedSlot")), 400, "A valid proposed date and slot are required");
        var row = existing(r, "professorId", "Only the addressed professor can propose a new time");
        transition(s(row, "status"), "RESCHEDULE_PROPOSED");
        checkNewTime(row, date, slot);
        var data = map("status", "RESCHEDULE_PROPOSED", "proposedDate", date, "proposedSlot", slot,
            "proposedStart", Schedule.time(slot, false), "proposedEnd", Schedule.time(slot, true),
            "professorRemark", or(body.get("remark"), "Proposed alternate slot: " + date + " at " + slot));
        var updated = db.update(TABLE, r.p("id"), data);
        return new Change(updated, row.get("studentId"), "Reschedule Proposed", name(row, "professor", "Faculty Member") +
            " proposed an alternate consultation time on " + date + " (" + slot + ").", "REQUEST_RESCHEDULE_PROPOSED", details(r), false);
    }

    private Change respond(Req r) {
        require(r.body().get("accept") instanceof Boolean, 400, "accept must be a boolean");
        boolean accept = (Boolean) r.body().get("accept");
        var row = existing(r, "studentId", "Only the requesting student can respond to reschedule proposals");
        require(eq(row.get("status"), "RESCHEDULE_PROPOSED"), 409, "No reschedule proposal is pending for this request");
        var data = map("status", "CANCELLED");
        if (accept) {
            String date = or(row.get("proposedDate"), s(row, "date"));
            String slot = or(row.get("proposedSlot"), s(row, "timeSlot"));
            require(validDate(date) && validSlot(slot), 409, "Invalid proposed date or slot");
            checkNewTime(row, date, slot);
            data = when(date, slot);
            data.putAll(map("status", "PENDING", "proposedStart", null, "proposedEnd", null, "proposedDate", null, "proposedSlot", null));
        }
        var updated = db.update(TABLE, r.p("id"), data);
        return new Change(updated, row.get("professorId"), accept ? "Proposed Time Agreed" : "Proposed Time Declined",
            name(row, "student", "Student") + (accept ? " agreed to" : " declined") + " the proposed consultation time.",
            accept ? "REQUEST_RESCHEDULE_AGREED" : "REQUEST_RESCHEDULE_DECLINED", details(r), false);
    }

    private Change reschedule(Req r) {
        var row = existing(r, "studentId", "Forbidden");
        require(eq(row.get("status"), "PENDING"), 409, "Only pending requests can be rescheduled by the student");
        var body = r.body();
        Object date = body.getOrDefault("newDate", body.get("date"));
        Object slot = body.getOrDefault("newSlot", body.get("timeSlot"));
        require(validDate(date) && validSlot(slot), 400, "A valid date and slot are required");
        checkNewTime(row, str(date), str(slot));
        var fields = when(str(date), str(slot));
        fields.put("status", "PENDING");
        var updated = db.update(TABLE, r.p("id"), fields);
        return new Change(updated, row.get("professorId"), "Request Rescheduled", name(row, "student", "Student") +
            " rescheduled consultation to " + date + " (" + slot + ").", "REQUEST_RESCHEDULED", details(r), false);
    }

    private Change cancel(Req r) {
        var row = existing(r, "studentId", "Only the requesting student can cancel this request");
        transition(s(row, "status"), "CANCELLED");
        var updated = db.update(TABLE, r.p("id"), map("status", "CANCELLED"));
        return new Change(updated, row.get("professorId"), "Meeting Cancelled", name(row, "student", "Student") +
            " cancelled their consultation request.", "REQUEST_CANCELLED", "Cancelled consultation request #" + r.p("id"), false);
    }

    private Object download(Req r) {
        var row = db.get(TABLE, r.p("id"));
        require(row != null && truth(row.get("attachmentUrl")), 404, "Attachment not found");
        require(r.admin() || eq(r.id(), row.get("studentId")) || eq(r.id(), row.get("professorId")), 403,
            "You are not authorized to download this file.");
        try {
            return storage.download(r, s(row, "attachmentUrl"), "attachments", s(row, "attachmentName"));
        } catch (ApiError error) {
            throw error;
        } catch (Exception error) {
            throw error(500, "Failed to download attachment");
        }
    }

    private Map<String, Object> existing(Req r, String permissionField, String denied) {
        var row = db.get(TABLE, r.p("id"));
        require(row != null, 404, "Meeting request not found");
        require(r.admin() || eq(r.id(), row.get(permissionField)), 403, denied);
        return row;
    }

    private String name(Map<String, Object> row, String relation, String fallback) {
        var user = db.get("User", row.get(relation + "Id"));
        return user == null ? fallback : or(user.get("name"), fallback);
    }

    private String details(Req r) { return "Consultation request #" + r.p("id"); }

    static void transition(String status, String target) {
        boolean allowed = switch (status) {
            case "PENDING" -> Set.of("ACCEPTED", "REJECTED", "CANCELLED", "RESCHEDULE_PROPOSED").contains(target);
            case "RESCHEDULE_PROPOSED" -> Set.of("PENDING", "CANCELLED").contains(target);
            default -> false;
        };
        require(allowed, 409, "Invalid status transition: " + status + " → " + target);
    }

    private Map<String, Object> when(String date, String slot) {
        return map("date", date, "timeSlot", slot, "startTime", Schedule.time(slot, false), "endTime", Schedule.time(slot, true));
    }

    private void checkNewTime(Map<String, Object> row, String date, String slot) {
        var conflict = conflict(s(row, "professorId"), s(row, "studentId"), date, slot);
        if (conflict != null) throw error(409, conflict.reason());
    }

    private Conflict conflict(String professor, String student, String date, String slot) {
        String now = iso(web.config.now());
        String today = now.substring(0, 10);
        if (date.compareTo(today) < 0 || date.equals(today) && Schedule.time(slot, false).compareTo(now.substring(11, 16)) <= 0) {
            return new Conflict("PAST_DATE", "Meeting date must be in the future.");
        }
        var faculty = db.get("User", professor);
        if (faculty == null || !eq(faculty.get("role"), "PROFESSOR") || !eq(faculty.get("status"), "ACTIVE")) {
            return new Conflict("NOT_FOUND", "Professor not found.");
        }
        int day = LocalDate.parse(date).getDayOfWeek().getValue() - 1;
        int period = Schedule.SLOTS.indexOf(slot);
        var profile = web.accounts.professorProfile(professor);
        var blocked = profile == null ? null : db.first("BlockedDate", "WHERE \"professorId\" = ? AND date = ?", profile.get("id"), date);
        if (blocked != null) return new Conflict("PROFESSOR_BLOCKED", "Professor is unavailable on this date (" + blocked.get("reason") + ").");
        var professorClass = db.first("TimetableEntry", Schedule.CELL, professor, day, period);
        if (professorClass != null) return new Conflict("PROFESSOR_CLASS_CONFLICT", "Professor is teaching \"" + professorClass.get("subject") + "\" at this period.");
        if (db.first(TABLE, "WHERE " + DATE_SLOT, professor, date, slot) != null) {
            return new Conflict("PROFESSOR_MEETING_BUSY", "This consultation slot is already booked and confirmed with another student.");
        }
        var studentClass = truth(student) ? db.first("TimetableEntry", Schedule.CELL, student, day, period) : null;
        if (studentClass != null) return new Conflict("STUDENT_CLASS_CONFLICT", "You have a scheduled academic class \"" + studentClass.get("subject") + "\" at this time.");
        return null;
    }

    static boolean validDate(Object value) {
        if (!(value instanceof String date) || !date.matches("\\d{4}-\\d{2}-\\d{2}")) return false;
        try { return LocalDate.parse(date).toString().equals(date); }
        catch (Exception error) { return false; }
    }

    static boolean validSlot(Object value) { return value instanceof String slot && Schedule.SLOTS.contains(slot); }
}
