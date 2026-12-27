package app;

import app.Core.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.http.*;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api")
public class Api {
    private final Core core;
    private final ObjectMapper json;
    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder();
    private final SecretKey key = Keys.hmacShaKeyFor(env("JWT_SECRET", UUID.randomUUID().toString() + UUID.randomUUID()).getBytes());
    private final Map<String, String[]> idem = new HashMap<>(); // key -> {body, orderId}
    private final Set<String> events = new HashSet<>();

    Api(Core core, ObjectMapper json) { this.core = core; this.json = json; }

    static String env(String k, String d) { String v = System.getenv(k); return v == null || v.isBlank() ? d : v; }
    static ApiError fail(int s, String code, String msg) { return new ApiError(s, code, msg); }
    static void must(boolean ok, String msg) { if (!ok) throw fail(400, "VALIDATION", msg); }
    static double num(Object o) { must(o instanceof Number, "number expected"); return ((Number) o).doubleValue(); }
    static double[] point(Object o) {
        if (!(o instanceof Map<?, ?> m)) return null;
        double lat = num(m.get("lat")), lng = num(m.get("lng"));
        must(Math.abs(lat) <= 90 && Math.abs(lng) <= 180, "invalid coordinates");
        return new double[] {lat, lng};
    }
    String token(User u) {
        return Jwts.builder().subject(u.id).expiration(new Date(System.currentTimeMillis() + 604_800_000)).signWith(key).compact();
    }
    User auth(String header, String... roles) {
        User u;
        try { u = core.users.get(Jwts.parser().verifyWith(key).build().parseSignedClaims(header.replace("Bearer ", "")).getPayload().getSubject()); }
        catch (Exception e) { throw fail(401, "UNAUTHORIZED", "Valid token required"); }
        if (u == null) throw fail(401, "UNAUTHORIZED", "Unknown user");
        if (roles.length > 0 && !List.of(roles).contains(u.role)) throw fail(403, "FORBIDDEN", "Wrong role");
        return u;
    }
    Order order(User u, String id) {
        Order o = core.orders.get(id);
        if (o == null) throw fail(404, "NOT_FOUND", "Order not found");
        if (!u.role.equals("admin") && !u.id.equals(o.customerId) && !u.id.equals(o.restaurantId) && !u.id.equals(o.riderId))
            throw fail(403, "FORBIDDEN", "Not your order");
        return o;
    }
    User newUser(String role, double[] near) {
        User u = new User();
        u.id = UUID.randomUUID().toString(); u.role = role; u.near = near;
        core.users.put(u.id, u);
        return u;
    }

    @PostMapping("/auth/register")
    public Object register(@RequestBody Map<String, Object> b) {
        String email = String.valueOf(b.get("email")), pw = String.valueOf(b.get("password")), role = String.valueOf(b.get("role"));
        must(email.contains("@") && pw.length() >= 8 && pw.length() <= 72, "email and password (8-72 chars) required");
        must(List.of("customer", "restaurant", "rider").contains(role), "invalid role");
        String hash = bcrypt.encode(pw);
        synchronized (core) {
            if (core.users.values().stream().anyMatch(u -> email.equals(u.email))) throw fail(409, "EXISTS", "Email already registered");
            User u = newUser(role, point(b.get("near")));
            u.email = email; u.hash = hash;
            return Map.of("id", u.id, "role", role, "token", token(u));
        }
    }
    @PostMapping("/auth/login")
    public Object login(@RequestBody Map<String, Object> b) {
        synchronized (core) {
            User u = core.users.values().stream().filter(x -> x.email != null && x.email.equals(b.get("email"))).findFirst().orElse(null);
            if (u == null || !bcrypt.matches(String.valueOf(b.get("password")), u.hash)) throw fail(401, "UNAUTHORIZED", "Wrong email or password");
            return Map.of("id", u.id, "role", u.role, "token", token(u));
        }
    }
    @PostMapping("/orders")
    public ResponseEntity<Object> create(@RequestHeader("Authorization") String h, @RequestHeader("Idempotency-Key") String k,
                                         @RequestBody Map<String, Object> b) throws Exception {
        String body = json.writeValueAsString(b);
        synchronized (core) {
            User c = auth(h, "customer");
            String[] prev = idem.get(c.id + ":" + k);
            if (prev != null) {
                if (!prev[0].equals(body)) throw fail(409, "KEY_REUSED", "Key used with a different body");
                return ResponseEntity.ok(core.view(core.orders.get(prev[1])));
            }
            User r = core.users.get(String.valueOf(b.getOrDefault("restaurant_id", b.get("restaurantId"))));
            must(r != null && r.role.equals("restaurant"), "valid restaurant_id required");
            double total = 0;
            if (b.get("total") != null) total = num(b.get("total"));
            else if (b.get("items") instanceof List<?> items)
                for (Object i : items) { Map<?, ?> m = (Map<?, ?>) i; total += num(m.get("price")) * (m.get("qty") == null ? 1 : num(m.get("qty"))); }
            must(total > 0, "positive total or items required");
            Order o = new Order();
            o.id = UUID.randomUUID().toString(); o.customerId = c.id; o.restaurantId = r.id; o.total = total;
            o.pickup = b.get("pickup") != null ? point(b.get("pickup")) : r.near;
            o.drop = b.get("drop") != null ? point(b.get("drop")) : c.near;
            must(o.pickup != null && o.drop != null, "pickup and drop {lat,lng} required");
            core.orders.put(o.id, o);
            idem.put(c.id + ":" + k, new String[] {body, o.id});
            core.setStatus(o, "PLACED");
            return ResponseEntity.status(201).body(core.view(o));
        }
    }
    // "FROM>TO" -> allowed roles
    static final Map<String, String> MOVES = Map.of(
        "PLACED>ACCEPTED", "restaurant", "PLACED>CANCELLED", "customer restaurant admin",
        "ACCEPTED>READY", "restaurant", "ACCEPTED>CANCELLED", "customer restaurant admin",
        "READY>PICKED_UP", "rider", "READY>CANCELLED", "restaurant admin", "PICKED_UP>DELIVERED", "rider");

    @PostMapping("/orders/{id}/status")
    public Object status(@RequestHeader("Authorization") String h, @PathVariable String id, @RequestBody Map<String, Object> b) {
        synchronized (core) {
            User u = auth(h);
            Order o = order(u, id);
            String to = String.valueOf(b.get("status")), roles = MOVES.get(o.status + ">" + to);
            if (roles == null) throw fail(409, "ILLEGAL_TRANSITION", o.status + " -> " + to + " not allowed");
            if (!List.of(roles.split(" ")).contains(u.role)) throw fail(403, "FORBIDDEN", "Role cannot make this change");
            if (to.equals("ACCEPTED") && !o.paid) throw fail(409, "UNPAID", "Payment has not succeeded");
            core.setStatus(o, to);
            if (to.equals("READY")) core.queue.add(o.id);
            if (to.equals("CANCELLED"))
                core.offers.values().stream().filter(f -> f.orderId.equals(id) && f.status.equals("PENDING")).forEach(f -> f.status = "CANCELLED");
            return core.view(o);
        }
    }
    User self(String h, String id) {
        User u = auth(h, "rider");
        if (!u.id.equals(id)) throw fail(403, "FORBIDDEN", "Not your rider id");
        return u;
    }
    @PostMapping("/riders/{id}/location")
    public Object location(@RequestHeader("Authorization") String h, @PathVariable String id, @RequestBody Map<String, Object> b) {
        synchronized (core) {
            self(h, id);
            double[] p = point(b);
            core.ping(id, p[0], p[1]);
            core.orders.values().stream().filter(o -> id.equals(o.riderId) && o.active()).forEach(core::publish);
            return Map.of("ok", true);
        }
    }
    @GetMapping("/riders/{id}/offers")
    public Object offers(@RequestHeader("Authorization") String h, @PathVariable String id) {
        synchronized (core) {
            self(h, id);
            return Map.of("offers", core.offers.values().stream()
                .filter(f -> f.riderId.equals(id) && f.status.equals("PENDING") && f.expires > System.currentTimeMillis())
                .map(f -> Map.of("offer_id", f.id, "order_id", f.orderId)).toList());
        }
    }
    @PostMapping("/riders/{id}/offers/{offerId}/accept")
    public Object accept(@RequestHeader("Authorization") String h, @PathVariable String id, @PathVariable String offerId) {
        synchronized (core) {
            self(h, id);
            Offer f = core.offers.get(offerId);
            if (f == null || !f.riderId.equals(id)) throw fail(409, "OFFER_UNAVAILABLE", "No such offer");
            Order o = core.orders.get(f.orderId);
            if (f.status.equals("ACCEPTED")) return core.view(o); // safe retry
            if (!f.status.equals("PENDING") || f.expires <= System.currentTimeMillis() || !o.status.equals("READY") || o.riderId != null)
                throw fail(409, "OFFER_UNAVAILABLE", "Offer expired or taken");
            f.status = "ACCEPTED"; o.riderId = id;
            core.publish(o);
            return core.view(o);
        }
    }
    @GetMapping("/orders/{id}")
    public Object get(@RequestHeader("Authorization") String h, @PathVariable String id) {
        synchronized (core) { return core.view(order(auth(h), id)); }
    }
    @GetMapping("/orders/{id}/track")
    public SseEmitter track(@RequestHeader(value = "Authorization", required = false) String h,
                            @RequestParam(required = false) String token, @PathVariable String id) {
        synchronized (core) { return core.subscribe(order(auth(h != null ? h : String.valueOf(token)), id)); }
    }
    @PostMapping("/payments/webhook")
    public Object webhook(@RequestHeader("X-Signature") String sig, @RequestBody byte[] raw) throws Exception {
        String t, v1;
        try { String[] p = sig.split(","); t = p[0].substring(2); v1 = p[1].substring(3);
              must(Math.abs(System.currentTimeMillis() / 1000 - Long.parseLong(t)) <= 300, "stale"); }
        catch (Exception e) { throw fail(401, "BAD_SIGNATURE", "Invalid or stale signature"); }
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(env("WEBHOOK_SECRET", "whsec_aiopen_r2_test").getBytes(), "HmacSHA256"));
        mac.update((t + ".").getBytes());
        String good = HexFormat.of().formatHex(mac.doFinal(raw));
        if (!MessageDigest.isEqual(good.getBytes(), v1.getBytes())) throw fail(401, "BAD_SIGNATURE", "Invalid signature");
        Map<?, ?> e = json.readValue(new String(raw, StandardCharsets.UTF_8), Map.class);
        synchronized (core) {
            String eventId = String.valueOf(e.get("id"));
            if (events.contains(eventId)) return Map.of("received", true, "duplicate", true);
            must(e.get("id") != null && "payment.succeeded".equals(e.get("type")) && e.get("data") instanceof Map, "Unsupported event");
            Map<?, ?> d = (Map<?, ?>) e.get("data");
            Order o = core.orders.get(String.valueOf(d.get("order_id")));
            if (o == null) throw fail(404, "NOT_FOUND", "Order not found");
            must(num(d.get("amount")) == o.total, "Amount mismatch");
            if (o.status.equals("CANCELLED")) throw fail(409, "CANCELLED", "Order cancelled; refund needed");
            events.add(eventId); o.paid = true; core.publish(o);
            return Map.of("received", true);
        }
    }
    @PostMapping("/support/ask")
    public Object ask(@RequestHeader("Authorization") String h, @RequestBody Map<String, Object> b) {
        synchronized (core) {
            Order o = order(auth(h, "customer"), String.valueOf(b.get("order_id")));
            String reason = core.delayReason(o);
            Integer eta = core.eta(o);
            return Map.of("order_id", o.id, "status", o.status, "delay_reason", reason,
                "answer", "Your order is " + o.status + ". Delay check: " + reason + "."
                    + (eta == null ? " No ETA yet." : " ETA about " + (eta + 59) / 60 + " minutes."));
        }
    }
    @PostMapping("/eval/actors")
    public Object actors(@RequestBody Map<String, Object> b) {
        if (!"true".equals(System.getenv("EVAL_MODE"))) throw fail(404, "NOT_FOUND", "Eval mode off");
        double[] near = point(b.get("near"));
        must(near != null, "near required");
        synchronized (core) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (String role : List.of("rider", "restaurant", "customer")) {
                List<Object> list = new ArrayList<>();
                int n = (int) num(b.getOrDefault(role + "s", 0));
                must(n >= 0 && n <= 1000, "count out of range");
                for (int i = 0; i < n; i++) {
                    User u = newUser(role, near);
                    if (role.equals("rider")) {
                        u.capacity = (int) num(b.getOrDefault("rider_capacity", 2));
                        core.ping(u.id, near[0], near[1]);
                        list.add(Map.of("id", u.id, "token", token(u), "capacity", u.capacity));
                    } else list.add(Map.of("id", u.id, "token", token(u)));
                }
                out.put(role + "s", list);
            }
            return out;
        }
    }
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Object> error(Exception e) {
        int s = 500; String code = "INTERNAL", msg = "Server error";
        if (e instanceof ApiError a) { s = a.status; code = a.code; msg = a.getMessage(); }
        else if (e instanceof ErrorResponse r) { s = r.getStatusCode().value(); code = "BAD_REQUEST"; msg = "Bad request"; }
        else if (e instanceof org.springframework.http.converter.HttpMessageNotReadableException) { s = 400; code = "BAD_REQUEST"; msg = "Invalid JSON"; }
        return ResponseEntity.status(s).contentType(MediaType.APPLICATION_JSON).body(Map.of("error", Map.of("code", code, "message", msg)));
    }
}
