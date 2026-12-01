package edu.tiet.sync;

import static edu.tiet.sync.Web.*;

import edu.tiet.sync.Web.Req;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

final class Workspace {
    private static final String FILES = "FileUpload";
    private final Web web;
    private final Database db;
    private final Storage storage;

    enum Item {
        TASK("tasks", "Task", "Task"),
        NOTE("notes", "Note", "Note"),
        LINK("links", "Link", "Link"),
        FILE("files", FILES, "File");

        final String path;
        final String table;
        final String label;

        Item(String path, String table, String label) {
            this.path = path;
            this.table = table;
            this.label = label;
        }

        String ownerColumn() { return this == FILE ? "ownerId" : "userId"; }
    }

    Workspace(Web web, Storage storage) {
        this.web = web;
        db = web.db;
        this.storage = storage;
    }

    void routes() {
        for (String base : List.of("/api/workspace", "/api")) {
            web.auth("GET", base + "/storage-used", r -> quota(r.id()));
            for (Item item : Item.values()) {
                web.auth("GET", base + "/" + item.path, r -> list(item, r.id(), false));
                web.auth("POST", base + "/" + item.path, r -> create(r, item));
                web.auth("POST", base + "/:ownerId/" + item.path, r -> create(r, item));
                web.auth("DELETE", base + "/" + item.path + "/:id", r -> remove(r, item));
                if (item == Item.TASK || item == Item.NOTE) {
                    web.auth("PATCH", base + "/" + item.path + "/:id", r -> change(r, item));
                }
            }
            web.auth("GET", base + "/files/:id/download", this::download);
        }
    }

    void summaryRoutes() {
        web.auth("GET", "/api/workspace/:ownerId", this::summary);
        web.auth("GET", "/api/:ownerId", this::summary);
    }

    private Object summary(Req r) {
        String owner = r.p("ownerId");
        require(allowed(r, owner), 403, "You can only access your own workspace");
        return map("tasks", list(Item.TASK, owner, true), "notes", list(Item.NOTE, owner, true), "links", list(Item.LINK, owner, true),
            "files", list(Item.FILE, owner, true), "quota", quota(owner));
    }

    private static boolean allowed(Req r, Object owner) { return r.admin() || eq(r.id(), owner); }

    private Object create(Req r, Item item) {
        String owner = or(r.p("ownerId"), r.id());
        require(allowed(r, owner), 403, "Forbidden");
        if (item == Item.FILE) return upload(r, owner);
        var body = r.body();
        var data = switch (item) {
            case TASK -> map("title", or(body.get("label"), or(body.get("title"), "New Task")),
                "dueDate", or(body.get("sub"), or(body.get("dueDate"), null)), "category", or(body.get("category"), "General"), "done", false);
            case NOTE -> map("title", or(body.get("title"), "Untitled Note"), "content", or(body.get("content"), ""));
            case LINK -> map("title", or(body.get("title"), "Resource Link"), "url", or(body.get("url"), "https://thapar.edu"));
            default -> throw new IllegalStateException("Unknown item type");
        };
        data.put("userId", owner);
        return withError("Failed to create " + item.label.toLowerCase(java.util.Locale.ROOT),
            () -> r.status(201, format(item, db.insert(item.table, data), false)));
    }

    private Object change(Req r, Item item) {
        return withError("Failed to update " + item.label.toLowerCase(java.util.Locale.ROOT), () -> db.write(() -> {
            var row = existing(r, item, "Forbidden");
            var body = r.body();
            var data = item == Item.NOTE ? pick(body, "title", "content") : taskChanges(body);
            return format(item, db.update(item.table, row.get("id"), data), false);
        }));
    }

    private Map<String, Object> taskChanges(Map<String, Object> body) {
        var data = map();
        if (body.containsKey("done")) data.put("done", body.get("done"));
        else if (body.containsKey("is_done")) data.put("done", body.get("is_done"));
        if (data.containsKey("done") && !(data.get("done") instanceof Boolean)) throw error(500, "Failed to update task");
        String title = or(body.get("label"), s(body, "title"));
        String due = or(body.get("sub"), s(body, "dueDate"));
        if (truth(title)) data.put("title", title);
        if (truth(due)) data.put("dueDate", due);
        if (truth(body.get("category"))) data.put("category", body.get("category"));
        return data;
    }

    private Object remove(Req r, Item item) {
        return withError("Failed to delete " + item.label.toLowerCase(java.util.Locale.ROOT), () -> db.write(() -> {
            var row = existing(r, item, "Forbidden");
            db.delete(item.table, r.p("id"));
            if (item == Item.FILE) {
                String url = s(row, "url");
                String key = url.startsWith("/uploads/") ? url.substring("/uploads/".length()) : "workspace/" + Storage.name(url);
                storage.delete(key);
                return success("File deleted");
            }
            return success();
        }));
    }

    private Map<String, Object> existing(Req r, Item item, String forbidden) {
        var row = db.get(item.table, r.p("id"));
        require(row != null, 404, item.label + " not found");
        require(allowed(r, row.get(item.ownerColumn())), 403, forbidden);
        return row;
    }

    private List<Map<String, Object>> list(Item item, String owner, boolean summary) {
        String order = item == Item.NOTE ? "updatedAt" : "createdAt";
        return db.list(item.table, "WHERE " + Database.quote(item.ownerColumn()) + " = ? ORDER BY " + Database.quote(order) + " DESC", owner)
            .stream().map(row -> format(item, row, summary)).toList();
    }

    private Map<String, Object> format(Item item, Map<String, Object> row, boolean summary) {
        var data = map("id", row.get("id"), "ownerId", row.get(item.ownerColumn()));
        switch (item) {
            case TASK -> {
                Object sub = summary ? or(row.get("dueDate"), "Academic Work") : row.get("dueDate");
                data.putAll(map("label", row.get("title"), "sub", sub, "category", row.get("category"), "is_done", row.get("done"), "done", row.get("done")));
            }
            case NOTE -> data.putAll(pick(row, "title", "content"));
            case LINK -> data.putAll(pick(row, "title", "url"));
            case FILE -> data.putAll(map("name", row.get("fileName"), "size", megabytes(((Number) row.get("sizeBytes")).longValue()), "url", row.get("url")));
        }
        return data;
    }

    private Object upload(Req r, String owner) {
        var file = r.file("file");
        require(file != null, 400, "No file uploaded");
        Storage.Saved saved = null;
        try {
            saved = storage.save(file, "workspace");
            String url = saved.url();
            var result = db.write(() -> {
                long used = used(owner);
                if (used + file.getSize() > web.config.quota()) {
                    throw new ApiError(400, map("error", "Storage quota exceeded. Delete existing files before uploading more.",
                        "usedBytes", used, "maxBytes", web.config.quota()));
                }
                return db.insert(FILES, map("ownerId", owner, "fileName", Storage.name(file.getOriginalFilename()),
                    "url", url, "sizeBytes", Math.toIntExact(file.getSize()), "mimeType", or(file.getContentType(), "application/octet-stream")));
            });
            return r.status(201, format(Item.FILE, result, false));
        } catch (Exception error) {
            if (saved != null) storage.delete(saved.key());
            if (error instanceof ApiError api) throw api;
            LOG.warn("File upload failed", error);
            throw error(500, "File upload failed");
        }
    }

    private Object download(Req r) {
        var row = existing(r, Item.FILE, "Not authorized to download this file");
        try {
            return storage.download(r, s(row, "url"), "workspace", s(row, "fileName"));
        } catch (ApiError error) {
            throw error;
        } catch (Exception error) {
            throw error(500, "Failed to download file");
        }
    }

    private long used(String owner) {
        return db.number("SELECT COALESCE(SUM(\"sizeBytes\"), 0) FROM \"FileUpload\" WHERE \"ownerId\" = ?", owner);
    }

    private Object quota(String owner) {
        long used = used(owner);
        long max = web.config.quota();
        double usedMB = megabytes(used);
        double maxMB = megabytes(max);
        return map("usedBytes", used, "usedMB", usedMB, "maxMB", maxMB, "percent", max == 0 && used == 0 ? null
            : Math.min(100, Math.round((used / (double) max) * 100)),
            "remainingMB", Math.max(0, Math.round((maxMB - usedMB) * 100) / 100.0));
    }

    static double megabytes(long bytes) { return Math.round(bytes * 100.0 / (1024 * 1024)) / 100.0; }

    private Object withError(String text, Supplier<Object> action) {
        try { return action.get(); }
        catch (ApiError error) { throw error; }
        catch (Exception error) { throw error(500, text); }
    }
}
