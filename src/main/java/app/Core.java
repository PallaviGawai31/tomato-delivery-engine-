package app;

import java.util.*;
import java.util.concurrent.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** In-memory state. Every read or write happens inside synchronized(core). */
@Service
public class Core {
    static class User { String id, role, email, hash; int capacity = 2; double[] near; }
    static class Order {
        String id, customerId, restaurantId, riderId, status; double total; boolean paid;
        double[] pickup, drop;
        List<Map<String, Object>> history = new ArrayList<>();
        Set<String> tried = new HashSet<>();
        boolean active() { return !status.equals("DELIVERED") && !status.equals("CANCELLED"); }
    }
    static class Offer { String id, orderId, riderId, status = "PENDING"; long expires; }
    static class Loc { double lat, lng; long seen; String cell; }

    final Map<String, User> users = new HashMap<>();
    final Map<String, Order> orders = new LinkedHashMap<>();
    final Map<String, Offer> offers = new HashMap<>();
    final Map<String, Loc> riders = new HashMap<>();
    final Map<String, Set<String>> grid = new HashMap<>();
    final Set<String> queue = new LinkedHashSet<>();
    final Map<String, List<SseEmitter>> subs = new ConcurrentHashMap<>();
    private final ExecutorService sender = Executors.newSingleThreadExecutor();

    static String cell(int x, int y) { return x + ":" + y; }
    static double km(double lat1, double lng1, double lat2, double lng2) {
        double h = Math.pow(Math.sin(Math.toRadians(lat2 - lat1) / 2), 2) + Math.cos(Math.toRadians(lat1))
                * Math.cos(Math.toRadians(lat2)) * Math.pow(Math.sin(Math.toRadians(lng2 - lng1) / 2), 2);
        return 12742 * Math.asin(Math.sqrt(h));
    }
    void ping(String id, double lat, double lng) {
        Loc l = riders.computeIfAbsent(id, k -> new Loc());
        if (l.cell != null) grid.get(l.cell).remove(id);
        l.lat = lat; l.lng = lng; l.seen = System.currentTimeMillis();
        l.cell = cell((int) Math.floor(lat * 100), (int) Math.floor(lng * 100));
        grid.computeIfAbsent(l.cell, k -> new HashSet<>()).add(id);
    }
    /** Open offers count too, so capacity is reserved when the offer is made. */
    long load(String rider) {
        return orders.values().stream().filter(o -> rider.equals(o.riderId) && o.active()).count()
             + offers.values().stream().filter(f -> f.riderId.equals(rider) && f.status.equals("PENDING")).count();
    }
    String nearest(Order o) {
        int x = (int) Math.floor(o.pickup[0] * 100), y = (int) Math.floor(o.pickup[1] * 100);
        String best = null; double bestKm = 5;
        for (int i = -5; i <= 5; i++) for (int j = -5; j <= 5; j++)
            for (String id : grid.getOrDefault(cell(x + i, y + j), Set.of())) {
                Loc l = riders.get(id);
                double d = km(o.pickup[0], o.pickup[1], l.lat, l.lng);
                if (d <= bestKm && System.currentTimeMillis() - l.seen < 60_000 && !o.tried.contains(id)
                        && load(id) < users.get(id).capacity) { best = id; bestKm = d; }
            }
        return best;
    }
    @Scheduled(fixedDelay = 200)
    public synchronized void dispatch() {
        long now = System.currentTimeMillis();
        for (Offer f : offers.values())
            if (f.status.equals("PENDING") && f.expires <= now) { f.status = "EXPIRED"; queue.add(f.orderId); }
        for (String id : new ArrayList<>(queue)) {
            Order o = orders.get(id);
            boolean open = offers.values().stream().anyMatch(f -> f.orderId.equals(id) && f.status.equals("PENDING"));
            if (!o.status.equals("READY") || o.riderId != null || open) { queue.remove(id); continue; }
            String rider = nearest(o);
            if (rider == null) { o.tried.clear(); continue; } // stays queued
            Offer f = new Offer();
            f.id = UUID.randomUUID().toString(); f.orderId = id; f.riderId = rider; f.expires = now + 30_000;
            offers.put(f.id, f); o.tried.add(rider); queue.remove(id);
        }
    }
    Integer eta(Order o) {
        Loc r = o.riderId == null ? null : riders.get(o.riderId);
        if (r == null || !o.active()) return null;
        double d = o.status.equals("PICKED_UP") ? km(r.lat, r.lng, o.drop[0], o.drop[1])
                : km(r.lat, r.lng, o.pickup[0], o.pickup[1]) + km(o.pickup[0], o.pickup[1], o.drop[0], o.drop[1]);
        return (int) Math.round(d / 20 * 3600); // seconds at 20 km/h
    }
    Map<String, Object> view(Order o) {
        Loc r = o.riderId == null ? null : riders.get(o.riderId);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", o.id); m.put("status", o.status); m.put("total", o.total); m.put("paid", o.paid);
        m.put("rider_id", o.riderId);
        m.put("rider_location", r == null ? null : Map.of("lat", r.lat, "lng", r.lng));
        m.put("eta_seconds", eta(o)); m.put("history", List.copyOf(o.history));
        return m;
    }
    void publish(Order o) {
        var data = view(o);
        for (SseEmitter e : subs.getOrDefault(o.id, List.of()))
            sender.submit(() -> {
                try { e.send(SseEmitter.event().name("update").data(data)); }
                catch (Exception x) { subs.get(o.id).remove(e); }
            });
    }
    SseEmitter subscribe(Order o) {
        SseEmitter e = new SseEmitter(3_600_000L);
        var list = subs.computeIfAbsent(o.id, k -> new CopyOnWriteArrayList<>());
        list.add(e);
        e.onCompletion(() -> list.remove(e));
        publish(o);
        return e;
    }
    void setStatus(Order o, String s) {
        o.status = s;
        o.history.add(Map.of("status", s, "at", System.currentTimeMillis()));
        publish(o);
    }
    /** Read-only support "tools": answers come only from stored order data. */
    String delayReason(Order o) {
        if (!o.active()) return o.status;
        if (o.status.equals("PLACED") && !o.paid) return "AWAITING_PAYMENT";
        if (o.status.equals("READY") && o.riderId == null) return "NO_RIDER_YET";
        long minutes = (System.currentTimeMillis() - (long) o.history.get(o.history.size() - 1).get("at")) / 60_000;
        return minutes > 20 ? "DELAYED_IN_" + o.status : "ON_TIME";
    }
}
