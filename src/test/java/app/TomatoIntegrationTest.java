package app;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
public class TomatoIntegrationTest {

    @Autowired
    private TestRestTemplate rest;

    private String[] register(String email, String role) {
        Map<String, Object> body = Map.of(
                "email", email,
                "password", "pass1234",
                "role", role,
                "name", role + "-test"
        );
        ResponseEntity<Map> res = rest.postForEntity("/api/auth/register", body, Map.class);
        assertEquals(HttpStatus.OK, res.getStatusCode(), "register failed: " + res.getBody());
        String token = (String) res.getBody().get("token");
        Object idObj = res.getBody().get("id");
        if (idObj == null && res.getBody().get("user") instanceof Map<?, ?> u) {
            idObj = u.get("id");
        }
        return new String[]{token, idObj != null ? idObj.toString() : "rest-1"};
    }

    private HttpHeaders authHeaders(String token) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (token != null) h.setBearerAuth(token);
        return h;
    }

    private String hmacSha256(String secret, String data) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] raw = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : raw) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    @Test
    void idempotentOrderCreationAndStateMachine() throws Exception {
        String custToken = register("cust_" + UUID.randomUUID() + "@test.com", "customer")[0];
        String[] restReg = register("rest_" + UUID.randomUUID() + "@test.com", "restaurant");
        String restToken = restReg[0];
        String restId = restReg[1];

        // First check idempotency-key on order creation
        String idemKey = UUID.randomUUID().toString();
        HttpHeaders h = authHeaders(custToken);
        h.set("Idempotency-Key", idemKey);
        Map<String, Object> orderReq = Map.of(
                "restaurant_id", restId,
                "total", 300,
                "pickup", Map.of("lat", 18.52, "lng", 73.85),
                "drop", Map.of("lat", 18.53, "lng", 73.86)
        );
        ResponseEntity<Map> r1 = rest.exchange("/api/orders", HttpMethod.POST, new HttpEntity<>(orderReq, h), Map.class);
        ResponseEntity<Map> r2 = rest.exchange("/api/orders", HttpMethod.POST, new HttpEntity<>(orderReq, h), Map.class);
        assertTrue(r1.getStatusCode().is2xxSuccessful());
        assertTrue(r2.getStatusCode().is2xxSuccessful());
        assertEquals(r1.getBody().get("id"), r2.getBody().get("id"), "Idempotency-Key must return same order");

        String orderId = (String) r1.getBody().get("id");

        // Illegal transition PLACED -> READY must be rejected
        ResponseEntity<Map> illegal = rest.exchange(
                "/api/orders/" + orderId + "/status",
                HttpMethod.POST,
                new HttpEntity<>(Map.of("status", "READY"), authHeaders(restToken)),
                Map.class
        );
        assertTrue(illegal.getStatusCode().is4xxClientError(), "Illegal transition PLACED -> READY should fail");
    }

    @Test
    void paymentWebhookRejectsForgedSignatureAndAcceptsValid() throws Exception {
        String custToken = register("paycust_" + UUID.randomUUID() + "@test.com", "customer")[0];
        String restId = register("payrest_" + UUID.randomUUID() + "@test.com", "restaurant")[1];
        HttpHeaders h = authHeaders(custToken);
        h.set("Idempotency-Key", UUID.randomUUID().toString());
        ResponseEntity<Map> orderRes = rest.exchange(
                "/api/orders",
                HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "restaurant_id", restId,
                        "total", 250,
                        "pickup", Map.of("lat", 18.52, "lng", 73.85),
                        "drop", Map.of("lat", 18.53, "lng", 73.86)
                ), h),
                Map.class
        );
        assertTrue(orderRes.getStatusCode().is2xxSuccessful(), "Order creation failed: " + orderRes.getBody());
        String orderId = (String) orderRes.getBody().get("id");

        String payload = String.format("{\"id\":\"%s\",\"type\":\"payment.succeeded\",\"data\":{\"order_id\":\"%s\",\"amount\":250}}",
                UUID.randomUUID(), orderId);
        long ts = Instant.now().getEpochSecond();

        // Forged signature (use java.net.http.HttpClient so 401 without WWW-Authenticate is returned cleanly)
        var client = java.net.http.HttpClient.newHttpClient();
        var baseUri = rest.getRootUri();
        var badHttpReq = java.net.http.HttpRequest.newBuilder()
                .uri(java.net.URI.create(baseUri + "/api/payments/webhook"))
                .header("Content-Type", "application/json")
                .header("X-Signature", "t=" + ts + ",v1=0000000000000000")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(payload))
                .build();
        var badRes = client.send(badHttpReq, java.net.http.HttpResponse.BodyHandlers.ofString());
        assertTrue(badRes.statusCode() >= 400 && badRes.statusCode() < 500, "Forged webhook signature must be rejected, got " + badRes.statusCode());

        // Valid signature
        String sig = hmacSha256("whsec_aiopen_r2_test", ts + "." + payload);
        var goodHttpReq = java.net.http.HttpRequest.newBuilder()
                .uri(java.net.URI.create(baseUri + "/api/payments/webhook"))
                .header("Content-Type", "application/json")
                .header("X-Signature", "t=" + ts + ",v1=" + sig)
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString(payload))
                .build();
        var goodRes = client.send(goodHttpReq, java.net.http.HttpResponse.BodyHandlers.ofString());
        assertEquals(200, goodRes.statusCode(), "Valid webhook signature must succeed, got " + goodRes.body());
    }
}
