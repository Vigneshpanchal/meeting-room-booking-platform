package com.acme.facility.web;

import com.acme.facility.Platform;
import com.acme.facility.app.SeedData;
import com.acme.facility.engine.AvailabilityService;
import com.acme.facility.engine.AvailabilityService.Alternative;
import com.acme.facility.engine.Conflict;
import com.acme.facility.model.ApprovalRequest;
import com.acme.facility.model.AuditEntry;
import com.acme.facility.model.Block;
import com.acme.facility.model.Booking;
import com.acme.facility.model.Employee;
import com.acme.facility.model.Equipment;
import com.acme.facility.model.Facility;
import com.acme.facility.model.RecurrenceRule;
import com.acme.facility.model.ResourceStatus;
import com.acme.facility.model.TimeSlot;
import com.acme.facility.service.AnalyticsService;
import com.acme.facility.service.BookingService.BookingRequest;
import com.acme.facility.service.BookingService.ConflictMode;
import com.acme.facility.service.BookingService.Rejection;
import com.acme.facility.service.BookingService.Result;
import com.acme.facility.service.FacilityAdminService.BlockResult;
import com.acme.facility.service.PlatformException;
import com.acme.facility.service.RecurringBookingService.SeriesPreview;
import com.acme.facility.service.RecurringBookingService.SeriesRequest;
import com.acme.facility.service.RecurringBookingService.SeriesResult;
import com.acme.facility.util.MutableClock;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DateTimeException;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Browser interface for the platform: a JSON API on top of the services plus the static page in {@code web/}.
 *
 * Run from the project folder: {@code java -cp out/main com.acme.facility.web.WebServer [port] [webDir]}
 * and open http://localhost:8080. It listens on the loopback interface only.
 *
 * Note: "Acting as" in the page is a demo login: the server trusts the employee id it is sent. A real deployment
 * would put authentication (SSO) in front and derive the employee from the session.
 */
public final class WebServer {

    private record Raw(String contentType, String body) {}

    private final Platform p;
    private final MutableClock clock;
    private final Path webRoot;
    private final ZoneId zone;

    private WebServer(Platform p, MutableClock clock, Path webRoot) {
        this.p = p;
        this.clock = clock;
        this.webRoot = webRoot.toAbsolutePath().normalize();
        this.zone = clock.getZone();
    }

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 8080;
        Path web = Path.of(args.length > 1 ? args[1] : "web");
        if (!Files.isRegularFile(web.resolve("index.html"))) {
            System.err.println("Cannot find " + web.toAbsolutePath() + "\\index.html. Run this command from the project folder (the one containing 'web' and 'src').");
            System.exit(1);
        }

        ZoneId zone = ZoneId.of("Asia/Kolkata");
        LocalDate today = LocalDate.now(zone);
        MutableClock clock = new MutableClock(today.minusDays(60).atTime(9, 0), zone);
        Platform p = Platform.withDefaults(clock);
        System.out.println("Loading sample organisation and booking history ...");
        SeedData.loadOrganisation(p);
        SeedData.simulateHistory(p, clock, today.minusDays(56), today.minusDays(1), 42L);
        SeedData.simulate(p, clock, today, today.plusDays(14), 43L, 5, 5); // a light upcoming calendar
        clock.goLive();
        var hk = p.bookings.housekeeping();
        System.out.printf("Loaded %d bookings (%d completed), %d audit entries.%n", p.store.bookings().size(), hk.completed(), p.audit.size());

        ScheduledExecutorService sched = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "housekeeping");
            t.setDaemon(true);
            return t;
        });
        sched.scheduleAtFixedRate(() -> {
            try { p.bookings.housekeeping(); } catch (Throwable t) { t.printStackTrace(); }
        }, 1, 1, TimeUnit.MINUTES);

        WebServer app = new WebServer(p, clock, web);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        server.createContext("/", app::handle);
        server.setExecutor(Executors.newFixedThreadPool(16));
        server.start();
        System.out.println("Facility booking platform is running at  http://localhost:" + port + "  (press Ctrl+C to stop)");
    }

    // =========================================================================================================
    // HTTP plumbing
    // =========================================================================================================
    private void handle(HttpExchange ex) throws IOException {
        try {
            String path = ex.getRequestURI().getPath();
            if (path.startsWith("/api/")) {
                String method = ex.getRequestMethod();
                Map<String, Object> body = method.equals("POST")
                        ? Json.parseObject(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8))
                        : Map.of();
                Object out = route(method, path.substring(5).split("/"), query(ex), body);
                if (out instanceof Raw r) sendBytes(ex, 200, r.contentType(), r.body().getBytes(StandardCharsets.UTF_8));
                else send(ex, 200, out);
            } else {
                serveStatic(ex, path);
            }
        } catch (PlatformException | IllegalArgumentException | DateTimeException e) {
            send(ex, 400, Map.of("error", String.valueOf(e.getMessage())));
        } catch (Throwable t) {
            t.printStackTrace();
            send(ex, 500, Map.of("error", "Internal error: " + t));
        } finally {
            ex.close();
        }
    }

    private void send(HttpExchange ex, int status, Object json) throws IOException {
        sendBytes(ex, status, "application/json; charset=utf-8", Json.write(json).getBytes(StandardCharsets.UTF_8));
    }

    private void sendBytes(HttpExchange ex, int status, String type, byte[] bytes) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.getResponseHeaders().set("Cache-Control", "no-store");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(bytes); }
    }

    private void serveStatic(HttpExchange ex, String path) throws IOException {
        String rel = path.equals("/") ? "index.html" : path.substring(1);
        Path file = webRoot.resolve(rel).normalize();
        if (!file.startsWith(webRoot) || !Files.isRegularFile(file)) {
            sendBytes(ex, 404, "text/plain; charset=utf-8", "Not found".getBytes(StandardCharsets.UTF_8));
            return;
        }
        String name = file.getFileName().toString();
        String type = name.endsWith(".html") ? "text/html; charset=utf-8" : name.endsWith(".css") ? "text/css; charset=utf-8"
                : name.endsWith(".js") ? "text/javascript; charset=utf-8" : name.endsWith(".svg") ? "image/svg+xml" : "application/octet-stream";
        sendBytes(ex, 200, type, Files.readAllBytes(file));
    }

    private static Map<String, String> query(HttpExchange ex) {
        Map<String, String> q = new LinkedHashMap<>();
        String raw = ex.getRequestURI().getRawQuery();
        if (raw == null) return q;
        for (String kv : raw.split("&")) {
            int i = kv.indexOf('=');
            String k = URLDecoder.decode(i < 0 ? kv : kv.substring(0, i), StandardCharsets.UTF_8);
            String v = i < 0 ? "" : URLDecoder.decode(kv.substring(i + 1), StandardCharsets.UTF_8);
            q.put(k, v);
        }
        return q;
    }

    // =========================================================================================================
    // Routing
    // =========================================================================================================
    private Object route(String method, String[] seg, Map<String, String> q, Map<String, Object> b) {
        String root = seg[0];
        boolean get = method.equals("GET"), post = method.equals("POST");
        switch (root) {
            case "meta" -> { if (get) return meta(); }
            case "availability" -> { if (get) return availability(q); }
            case "search" -> { if (post) return search(b); }
            case "bookings" -> {
                if (seg.length == 1 && get) return listBookings(q);
                if (seg.length == 1 && post) return resultMap(p.bookings.request(bookingRequest(b)));
                if (seg.length == 3 && post && seg[2].equals("cancel")) {
                    return mapBooking(p.bookings.cancel(seg[1], str(b, "actor"), optStr(b, "reason")));
                }
                if (seg.length == 3 && post && seg[2].equals("reschedule")) {
                    return resultMap(p.bookings.reschedule(seg[1], slot(b), str(b, "actor")));
                }
            }
            case "series" -> {
                if (seg.length == 2 && post && seg[1].equals("preview")) return seriesPreview(b);
                if (seg.length == 1 && post) return seriesCreate(b);
                if (seg.length == 3 && post && seg[2].equals("cancel")) {
                    List<Booking> c = p.recurring.cancelSeries(seg[1], str(b, "actor"), optStr(b, "reason"));
                    return Map.of("cancelled", c.size());
                }
            }
            case "approvals" -> {
                if (seg.length == 1 && get) return pendingApprovals(q.get("approver"));
                if (seg.length == 3 && post && seg[2].equals("decide")) {
                    ApprovalRequest ar = p.approvals.decide(seg[1], str(b, "approver"), bool(b, "approve"), optStr(b, "comment"));
                    return mapApproval(ar);
                }
            }
            case "blocks" -> {
                if (seg.length == 1 && get) return listBlocks();
                if (seg.length == 1 && post) return addBlock(b);
                if (seg.length == 3 && post && seg[2].equals("remove")) {
                    p.admin.removeBlock(seg[1], str(b, "actor"));
                    return Map.of("removed", seg[1]);
                }
            }
            case "facilities", "equipment" -> {
                if (seg.length == 3 && post && seg[2].equals("status")) {
                    ResourceStatus st = ResourceStatus.valueOf(str(b, "status"));
                    List<Booking> affected = root.equals("facilities")
                            ? p.admin.setFacilityStatus(seg[1], st, str(b, "actor"))
                            : p.admin.setEquipmentStatus(seg[1], st, str(b, "actor"));
                    return Map.of("status", st, "affectedBookings", affected.stream().map(this::mapBooking).toList());
                }
            }
            case "analytics" -> { if (get) return analytics(q); }
            case "analytics.csv" -> { if (get) return new Raw("text/csv; charset=utf-8", AnalyticsService.toCsv(report(q))); }
            case "audit" -> { if (get) return audit(q); }
            default -> { }
        }
        throw new PlatformException("Unknown endpoint " + method + " /api/" + String.join("/", seg));
    }

    // =========================================================================================================
    // Endpoints
    // =========================================================================================================
    private Object meta() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("now", LocalDateTime.now(clock).withSecond(0).withNano(0).toString());
        List<Object> emps = new ArrayList<>();
        p.store.employees().stream().sorted(Comparator.comparing(Employee::id)).forEach(e -> {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("id", e.id()); x.put("name", e.name()); x.put("role", e.role()); x.put("department", e.department());
            x.put("office", e.office()); x.put("managerId", e.managerId()); x.put("canApprove", e.role().canApprove());
            emps.add(x);
        });
        m.put("employees", emps);
        List<Object> facs = new ArrayList<>();
        for (Facility f : p.store.facilities()) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("id", f.id()); x.put("name", f.name()); x.put("office", f.office()); x.put("floor", f.floor());
            x.put("kind", f.kind()); x.put("capacity", f.capacity()); x.put("status", f.status());
            x.put("minRole", f.rules().minRole()); x.put("requiresApproval", f.rules().requiresApproval());
            x.put("opens", f.rules().opens().toString()); x.put("closes", f.rules().closes().toString());
            x.put("maxDuration", f.rules().maxDurationMinutes()); x.put("buffer", f.rules().bufferMinutes());
            x.put("equipment", p.store.equipmentIn(f.id()).stream().map(e -> e.type() + "").toList());
            facs.add(x);
        }
        m.put("facilities", facs);
        List<Object> eqs = new ArrayList<>();
        for (Equipment e : p.store.equipment()) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("id", e.id()); x.put("name", e.name()); x.put("type", e.type()); x.put("office", e.office());
            x.put("homeFacilityId", e.homeFacilityId()); x.put("fixed", e.isFixed()); x.put("status", e.status());
            eqs.add(x);
        }
        m.put("equipment", eqs);
        m.put("offices", p.store.facilities().stream().map(Facility::office).distinct().sorted().toList());
        m.put("equipmentTypes", Equipment.Type.values());
        return m;
    }

    private Object availability(Map<String, String> q) {
        String fid = need(q, "facility");
        Facility f = p.store.facility(fid);
        if (f == null) throw new PlatformException("Unknown room " + fid);
        LocalDate date = LocalDate.parse(need(q, "date"));
        TimeSlot day = TimeSlot.of(date, LocalTime.MIN, LocalTime.of(23, 59));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("facility", f.name());
        m.put("opens", f.rules().opens().toString());
        m.put("closes", f.rules().closes().toString());
        m.put("open", f.rules().isOpenOn(date.getDayOfWeek()));
        m.put("status", f.status());
        m.put("free", p.availability.freeSlots(fid, date, 30).stream().map(s -> Map.of("start", s.start().toString(), "end", s.end().toString())).toList());
        m.put("bookings", p.index.active(fid).stream().filter(x -> x.slot().overlaps(day)).map(this::mapBooking).toList());
        m.put("blocks", p.store.blocksFor(fid).stream().filter(x -> x.slot().overlaps(day)).map(this::mapBlock).toList());
        return m;
    }

    private Object search(Map<String, Object> b) {
        Set<Equipment.Type> needs = new HashSet<>();
        for (String s : list(b, "needs")) needs.add(Equipment.Type.valueOf(s));
        String office = optStr(b, "office");
        var query = new AvailabilityService.Query(str(b, "employee"), office == null || office.isBlank() ? null : office,
                slot(b), intv(b, "attendees", 1), needs);
        List<Object> out = new ArrayList<>();
        for (var o : p.availability.findRooms(query)) {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("facilityId", o.room().id()); x.put("name", o.room().name()); x.put("office", o.room().office());
            x.put("floor", o.room().floor()); x.put("capacity", o.room().capacity()); x.put("kind", o.room().kind());
            x.put("spareSeats", o.spareSeats());
            x.put("installed", p.store.equipmentIn(o.room().id()).stream().map(e -> e.type() + "").toList());
            x.put("portable", o.portableEquipmentIds().stream().map(id -> Map.of("id", id, "name", p.store.equipment(id).name())).toList());
            x.put("requiresApproval", p.approvals.matchedRuleIds(draft(b, o.room().id(), o.portableEquipmentIds()), 1).size() > 0);
            out.add(x);
        }
        return Map.of("rooms", out);
    }

    /** A throw-away booking (never stored) so approval rules can be evaluated for a search result. */
    private Booking draft(Map<String, Object> b, String facilityId, List<String> equipmentIds) {
        return new Booking("DRAFT", str(b, "employee"), "", facilityId, equipmentIds, intv(b, "attendees", 1), slot(b), null, 1, clock.instant());
    }

    private Object listBookings(Map<String, String> q) {
        LocalDateTime now = LocalDateTime.now(clock);
        List<Booking> l;
        if ("all".equals(q.get("scope"))) {
            l = p.store.bookings().stream().filter(x -> x.slot().end().isAfter(now))
                    .sorted(Comparator.comparing((Booking x) -> x.slot().start())).limit(300).toList();
        } else {
            String emp = need(q, "employee");
            l = p.store.bookings().stream().filter(x -> x.requesterId().equals(emp))
                    .sorted(Comparator.comparing((Booking x) -> x.slot().start()).reversed()).limit(200).toList();
        }
        return l.stream().map(this::mapBooking).toList();
    }

    private BookingRequest bookingRequest(Map<String, Object> b) {
        String room = optStr(b, "facility");
        return new BookingRequest(str(b, "employee"), optStr(b, "purpose") == null ? "" : optStr(b, "purpose"),
                room == null || room.isBlank() ? null : room, list(b, "equipment"), slot(b), intv(b, "attendees", 1));
    }

    private Object seriesPreview(Map<String, Object> b) {
        SeriesPreview pv = p.recurring.preview(new SeriesRequest(bookingRequest(b), rule(b), mode(b)));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("errors", pv.errors());
        m.put("allAvailable", pv.allAvailable());
        m.put("conflictCount", pv.conflictCount());
        m.put("occurrences", pv.occurrences().stream().map(o -> {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("index", o.index()); x.put("start", o.slot().start().toString()); x.put("end", o.slot().end().toString());
            x.put("available", o.available());
            x.put("conflicts", conflicts(o.conflicts()));
            x.put("alternatives", alternatives(o.alternatives()));
            return x;
        }).toList());
        return m;
    }

    private Object seriesCreate(Map<String, Object> b) {
        SeriesResult r = p.recurring.create(new SeriesRequest(bookingRequest(b), rule(b), mode(b)));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("success", r.success());
        m.put("seriesId", r.seriesId());
        m.put("errors", r.errors());
        m.put("created", r.created().stream().map(this::mapBooking).toList());
        m.put("skipped", r.skipped().stream().map(this::mapRejection).toList());
        m.put("approvals", r.approvals().stream().map(this::mapApproval).toList());
        return m;
    }

    private RecurrenceRule rule(Map<String, Object> b) {
        RecurrenceRule.Frequency f = RecurrenceRule.Frequency.valueOf(str(b, "frequency").toUpperCase());
        Set<DayOfWeek> days = EnumSet.noneOf(DayOfWeek.class);
        for (String d : list(b, "days")) days.add(DayOfWeek.valueOf(d.toUpperCase()));
        return new RecurrenceRule(f, intv(b, "interval", 1), days, null, intv(b, "count", 4));
    }

    private ConflictMode mode(Map<String, Object> b) {
        return "SKIP_CONFLICTS".equals(optStr(b, "mode")) ? ConflictMode.SKIP_CONFLICTS : ConflictMode.ALL_OR_NOTHING;
    }

    private Object pendingApprovals(String approver) {
        if (approver == null) throw new PlatformException("approver is required");
        return p.approvals.pendingFor(approver).stream().map(this::mapApproval).toList();
    }

    private Object listBlocks() {
        LocalDateTime now = LocalDateTime.now(clock);
        List<Object> out = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        p.store.facilities().forEach(f -> ids.add(f.id()));
        p.store.equipment().forEach(e -> ids.add(e.id()));
        for (String id : ids) {
            for (Block bl : p.store.blocksFor(id)) {
                if (bl.slot().end().isAfter(now)) out.add(mapBlock(bl));
            }
        }
        return out;
    }

    private Object addBlock(Map<String, Object> b) {
        BlockResult r = p.admin.addBlock(str(b, "resource"), slot(b), Block.Type.valueOf(str(b, "type")),
                optStr(b, "reason") == null ? "" : optStr(b, "reason"), str(b, "actor"), bool(b, "cancelAffected"));
        return Map.of("block", mapBlock(r.block()), "affected", r.affected().size(), "cancelled", r.cancelled().size());
    }

    private AnalyticsService.Report report(Map<String, String> q) {
        LocalDate to = q.containsKey("to") ? LocalDate.parse(q.get("to")) : LocalDate.now(clock);
        LocalDate from = q.containsKey("from") ? LocalDate.parse(q.get("from")) : to.minusDays(55);
        if (to.isBefore(from)) throw new PlatformException("'to' must not be before 'from'");
        return p.analytics.generate(from, to, 20.0);
    }

    private Object analytics(Map<String, String> q) { return report(q); }

    private Object audit(Map<String, String> q) {
        String entity = q.get("entity");
        int limit = q.containsKey("limit") ? Integer.parseInt(q.get("limit")) : 100;
        List<AuditEntry> all = entity == null || entity.isBlank() ? p.audit.all() : p.audit.history(entity.trim());
        List<Object> out = new ArrayList<>();
        for (int i = all.size() - 1; i >= 0 && out.size() < limit; i--) {
            AuditEntry e = all.get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            Employee who = p.store.employee(e.actorId());
            m.put("seq", e.seq());
            m.put("at", LocalDateTime.ofInstant(e.at(), zone).withNano(0).toString());
            m.put("actor", e.actorId()); m.put("actorName", who == null ? e.actorId() : who.name());
            m.put("action", e.action()); m.put("entityType", e.entityType()); m.put("entityId", e.entityId());
            m.put("details", e.details());
            out.add(m);
        }
        return out;
    }

    // =========================================================================================================
    // Mapping domain objects to JSON-friendly maps
    // =========================================================================================================
    private Map<String, Object> mapBooking(Booking b) {
        Map<String, Object> m = new LinkedHashMap<>();
        Employee e = p.store.employee(b.requesterId());
        Facility f = p.store.facility(b.facilityId());
        m.put("id", b.id()); m.put("status", b.status());
        m.put("requesterId", b.requesterId()); m.put("requesterName", e == null ? b.requesterId() : e.name());
        m.put("purpose", b.purpose());
        m.put("facilityId", b.facilityId()); m.put("facilityName", f == null ? null : f.name());
        m.put("equipment", b.equipmentIds().stream().map(id -> {
            Equipment eq = p.store.equipment(id);
            return Map.of("id", id, "name", eq == null ? id : eq.name());
        }).toList());
        m.put("attendees", b.attendees());
        m.put("start", b.slot().start().toString()); m.put("end", b.slot().end().toString());
        m.put("seriesId", b.seriesId()); m.put("occurrence", b.occurrence());
        m.put("late", b.lateCancellation()); m.put("cancelReason", b.cancelReason());
        m.put("approvals", p.store.approvalsForBooking(b.id()).stream().map(a -> {
            Map<String, Object> x = new LinkedHashMap<>();
            x.put("id", a.id()); x.put("status", a.status()); x.put("requiredRole", a.requiredRole());
            Employee ap = p.store.employee(a.assignedApproverId());
            x.put("assignedApprover", ap == null ? null : ap.name()); x.put("rules", a.ruleNames());
            return x;
        }).toList());
        return m;
    }

    private Map<String, Object> mapApproval(ApprovalRequest a) {
        Map<String, Object> m = new LinkedHashMap<>();
        Employee req = p.store.employee(a.requesterId());
        Employee ap = p.store.employee(a.assignedApproverId());
        Employee by = p.store.employee(a.decidedBy());
        m.put("id", a.id()); m.put("status", a.status()); m.put("requiredRole", a.requiredRole());
        m.put("requesterId", a.requesterId()); m.put("requesterName", req == null ? a.requesterId() : req.name());
        m.put("assignedApprover", ap == null ? null : ap.name());
        m.put("rules", a.ruleNames()); m.put("bookingCount", a.bookingIds().size());
        m.put("comment", a.comment()); m.put("decidedBy", by == null ? a.decidedBy() : by.name());
        Booking first = p.store.booking(a.bookingIds().get(0));
        m.put("first", first == null ? null : mapBooking(first));
        m.put("bookingStatuses", a.bookingIds().stream().map(id -> p.store.booking(id)).filter(x -> x != null).map(x -> x.status().toString()).toList());
        return m;
    }

    private Map<String, Object> mapBlock(Block bl) {
        Map<String, Object> m = new LinkedHashMap<>();
        Facility f = p.store.facility(bl.resourceId());
        Equipment e = p.store.equipment(bl.resourceId());
        m.put("id", bl.id()); m.put("resourceId", bl.resourceId());
        m.put("resourceName", f != null ? f.name() : e != null ? e.name() : bl.resourceId());
        m.put("type", bl.type()); m.put("reason", bl.reason());
        m.put("start", bl.slot().start().toString()); m.put("end", bl.slot().end().toString());
        return m;
    }

    private List<Object> conflicts(List<Conflict> cs) {
        List<Object> out = new ArrayList<>();
        for (Conflict c : cs) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("type", c.type()); m.put("resourceId", c.resourceId()); m.put("message", c.message());
            m.put("conflictingBookingId", c.conflictingBookingId());
            out.add(m);
        }
        return out;
    }

    private List<Object> alternatives(List<Alternative> alts) {
        List<Object> out = new ArrayList<>();
        for (Alternative a : alts) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", a.kind()); m.put("facilityId", a.facilityId()); m.put("facilityName", a.facilityName());
            m.put("start", a.slot().start().toString()); m.put("end", a.slot().end().toString()); m.put("note", a.note());
            out.add(m);
        }
        return out;
    }

    private Map<String, Object> mapRejection(Rejection r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("index", r.index() + 1);
        m.put("start", r.request().slot().start().toString()); m.put("end", r.request().slot().end().toString());
        m.put("conflicts", conflicts(r.conflicts()));
        m.put("alternatives", alternatives(r.alternatives()));
        return m;
    }

    private Map<String, Object> resultMap(Result r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("success", r.success());
        m.put("booking", r.booking() == null ? null : mapBooking(r.booking()));
        m.put("needsApproval", r.needsApproval());
        m.put("approvals", r.approvals().stream().map(this::mapApproval).toList());
        m.put("conflicts", conflicts(r.conflicts()));
        m.put("alternatives", alternatives(r.alternatives()));
        return m;
    }

    // =========================================================================================================
    // Request-body helpers
    // =========================================================================================================
    private static TimeSlot slot(Map<String, Object> b) {
        LocalDate d = LocalDate.parse(str(b, "date"));
        return TimeSlot.of(d, LocalTime.parse(str(b, "start")), LocalTime.parse(str(b, "end")));
    }

    private static String str(Map<String, Object> b, String k) {
        Object v = b.get(k);
        if (v == null || v.toString().isBlank()) throw new PlatformException("Missing field '" + k + "'");
        return v.toString();
    }

    private static String optStr(Map<String, Object> b, String k) {
        Object v = b.get(k);
        return v == null || v.toString().isBlank() ? null : v.toString();
    }

    private static int intv(Map<String, Object> b, String k, int def) {
        Object v = b.get(k);
        if (v == null || v.toString().isBlank()) return def;
        return v instanceof Number n ? n.intValue() : Integer.parseInt(v.toString().trim());
    }

    private static boolean bool(Map<String, Object> b, String k) {
        Object v = b.get(k);
        return v instanceof Boolean x ? x : v != null && Boolean.parseBoolean(v.toString());
    }

    private static List<String> list(Map<String, Object> b, String k) {
        Object v = b.get(k);
        List<String> out = new ArrayList<>();
        if (v instanceof List<?> l) for (Object o : l) out.add(String.valueOf(o));
        return out;
    }

    private static String need(Map<String, String> q, String k) {
        String v = q.get(k);
        if (v == null || v.isBlank()) throw new PlatformException("Missing parameter '" + k + "'");
        return v;
    }
}
