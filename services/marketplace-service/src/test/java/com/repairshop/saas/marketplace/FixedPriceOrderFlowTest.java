package com.repairshop.saas.marketplace;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Fixed-price Buy flow on in-memory H2: publish -> buy -> confirm -> assign -> pickup -> deliver, plus visit shop, failures, permissions, idempotency. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:fixedprice;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=20000",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.jpa.hibernate.ddl-auto=create-drop",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.H2Dialect",
        "app.jwt.secret=" + FixedPriceOrderFlowTest.SECRET
})
@AutoConfigureMockMvc
class FixedPriceOrderFlowTest {

    static final String SECRET = "fixed-price-test-secret-0123456789-abcdefghijklmnop";

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Autowired com.repairshop.saas.marketplace.service.FixedPriceOrderService svc;
    // Attendance SQL is PostgreSQL-only; its rule is covered by StaffAttendanceGateTest / EmployeeAttendanceDbTest.
    @org.springframework.test.context.bean.override.mockito.MockitoBean
    com.repairshop.saas.marketplace.service.StaffAttendanceGate attendanceGate;

    private final java.util.concurrent.atomic.AtomicReference<java.time.Instant> now =
            new java.util.concurrent.atomic.AtomicReference<>(java.time.Instant.now());

    @org.junit.jupiter.api.BeforeEach
    void clock() {
        com.repairshop.saas.marketplace.service.FixedPriceOrderService target =
                org.springframework.test.util.AopTestUtils.getUltimateTargetObject(svc);
        target.setClock(new java.time.Clock() {
            public java.time.ZoneId getZone() { return java.time.ZoneOffset.UTC; }
            public java.time.Clock withZone(java.time.ZoneId z) { return this; }
            public java.time.Instant instant() { return now.get(); }
        });
    }

    @org.junit.jupiter.api.BeforeEach
    void staffDirectory() { seedStaff(); }

    /** Employee directory for the shop-employee check (H2 here; the PostgreSQL subclass seeds real tables). */
    protected void seedStaff() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS users (id UUID PRIMARY KEY, shop_id UUID NOT NULL, is_active BOOLEAN)");
        jdbc.update("MERGE INTO users (id, shop_id, is_active) KEY (id) VALUES (?, ?, TRUE)", staffId, shopA);
        jdbc.update("MERGE INTO users (id, shop_id, is_active) KEY (id) VALUES (?, ?, TRUE)", foreignStaff, UUID.randomUUID());
    }

    protected final UUID shopA = UUID.randomUUID();
    protected final UUID staffId = UUID.randomUUID();
    protected final UUID foreignStaff = UUID.randomUUID();
    private final String owner = token(UUID.randomUUID(), shopA, "SHOP_OWNER", "OWNER");
    private final String otherOwner = token(UUID.randomUUID(), UUID.randomUUID(), "SHOP_OWNER", "OWNER");
    private final String staff = token(staffId, shopA, "TECHNICIAN", null);
    private final String otherStaff = token(UUID.randomUUID(), shopA, "TECHNICIAN", null);
    private final String customer = token(UUID.randomUUID(), null, "CUSTOMER", null);
    private final String customer2 = token(UUID.randomUUID(), null, "CUSTOMER", null);

    private static String token(UUID userId, UUID shopId, String role, String loginScope) {
        var b = Jwts.builder().subject(userId.toString()).claim("roles", List.of(role));
        if (shopId != null) b.claim("shopId", shopId.toString());
        if (loginScope != null) b.claim("loginScope", loginScope);
        return "Bearer " + b.signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();
    }

    private JsonNode call(MockHttpServletRequestBuilder req, String auth, Object body, int expected) throws Exception {
        req.header("Authorization", auth);
        if (body != null) req.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        MvcResult r = mvc.perform(req).andExpect(status().is(expected)).andReturn();
        String text = r.getResponse().getContentAsString(StandardCharsets.UTF_8);
        return text.isBlank() ? null : json.readTree(text);
    }

    private String publish(int qty, String fulfilment) throws Exception {
        Map<String, Object> p = new HashMap<>();
        p.put("title", "Apple iPhone 14 (128 GB)");
        p.put("price", 52999);
        p.put("status", "ACTIVE");
        p.put("listingType", "ACCESSORY");
        p.put("itemCondition", "NEW");
        p.put("quantity", qty);
        p.put("fulfilmentOptions", List.of(fulfilment));
        return call(post("/shop/marketplace/products"), owner, p, 200).get("id").asText();
    }

    private Map<String, Object> order(String productId, String fulfilment, String key) {
        Map<String, Object> b = new HashMap<>();
        b.put("productId", productId);
        b.put("fulfilmentType", fulfilment);
        b.put("idempotencyKey", key);
        b.put("expectedUnitPrice", 52999);
        b.put("deliveryAddress", "No.12, Gandhi Street, Chennai");
        return b;
    }

    @Test
    void homeDeliveryEndToEnd() throws Exception {
        String pid = publish(2, "SHIPPING");

        // price tamper rejected
        Map<String, Object> bad = order(pid, "HOME_DELIVERY", "k0");
        bad.put("expectedUnitPrice", 1);
        call(post("/customer/buy-orders"), customer, bad, 409);
        // online (prepaid) payment is not faked; UPI / CARD / COD are paid on delivery (BuyOrderPayMethodTest)
        Map<String, Object> online = order(pid, "HOME_DELIVERY", "k0");
        online.put("paymentMethod", "ONLINE");
        call(post("/customer/buy-orders"), customer, online, 400);

        JsonNode o = call(post("/customer/buy-orders"), customer, order(pid, "HOME_DELIVERY", "k1"), 200);
        String id = o.get("id").asText();
        String otp = o.get("handoverOtp").asText();
        assertEquals("PLACED", o.get("status").asText());
        assertEquals(0, new java.math.BigDecimal("52999").compareTo(o.get("totalAmount").decimalValue()));
        // idempotent replay returns same order, no extra stock taken
        assertEquals(id, call(post("/customer/buy-orders"), customer, order(pid, "HOME_DELIVERY", "k1"), 200).get("id").asText());
        assertEquals(1, call(get("/shop/marketplace/products/" + pid), owner, null, 200).get("soldQuantity").asInt());

        // permissions
        call(get("/customer/buy-orders/" + id), customer2, null, 404);
        call(post("/shop/buy-orders/" + id + "/confirm"), otherOwner, null, 404);
        call(post("/staff/buy-orders/" + id + "/accept"), staff, null, 404); // not assigned yet

        call(post("/shop/buy-orders/" + id + "/confirm"), owner, null, 200);
        // cross-shop employee cannot be assigned
        call(post("/shop/buy-orders/" + id + "/assign"), owner, Map.of("staffUserId", foreignStaff.toString()), 400);
        call(post("/shop/buy-orders/" + id + "/assign"), owner, Map.of("staffUserId", staffId.toString()), 200);
        call(post("/staff/buy-orders/" + id + "/accept"), otherStaff, null, 404);
        assertEquals(1, call(get("/staff/buy-orders"), staff, null, 200).size());
        call(post("/staff/buy-orders/" + id + "/accept"), staff, null, 200);
        call(post("/staff/buy-orders/" + id + "/pickup"), staff, Map.of("productVerified", false), 400);
        call(post("/staff/buy-orders/" + id + "/pickup"), staff,
                Map.of("productVerified", true, "imei", "123456789012345", "photos", List.of("https://cdn.neargfix.com/p1.jpg")), 400); // bad Luhn
        call(post("/staff/buy-orders/" + id + "/pickup"), staff,
                Map.of("productVerified", true, "imei", "490154203237518", "photos", List.of("https://cdn.neargfix.com/p1.jpg")), 200);
        JsonNode sv = call(get("/staff/buy-orders/" + id), staff, null, 200);
        assertEquals("490154203237518", sv.get("verifiedImei").asText());
        assertEquals(false, sv.has("handoverOtp")); // employee never sees the OTP
        assertEquals(true, sv.has("shopAddress") && sv.has("customerName"));
        call(post("/staff/buy-orders/" + id + "/start-delivery"), staff, null, 200);

        Map<String, Object> deliver = new HashMap<>(Map.of("amountCollected", 52999, "otp", "XXXX",
                "photos", List.of("https://cdn.neargfix.com/d1.jpg")));
        call(post("/staff/buy-orders/" + id + "/deliver"), staff, deliver, 400); // wrong OTP
        deliver.put("otp", otp);
        deliver.put("amountCollected", 100);
        call(post("/staff/buy-orders/" + id + "/deliver"), staff, deliver, 400); // short payment
        deliver.put("amountCollected", 52999);
        assertEquals("DELIVERED", call(post("/staff/buy-orders/" + id + "/deliver"), staff, deliver, 200).get("status").asText());
        call(post("/staff/buy-orders/" + id + "/deliver"), staff, deliver, 200); // idempotent

        JsonNode c = call(get("/customer/buy-orders/" + id), customer, null, 200);
        assertEquals("PAID", c.get("paymentStatus").asText());
        assertEquals(7, c.get("events").size());
        assertEquals("DELIVERED", call(get("/shop/buy-orders/" + id), owner, null, 200).get("status").asText());
        call(post("/customer/buy-orders/" + id + "/cancel"), customer, null, 409);
    }

    @Test
    void stockLimitFailedDeliveryAndReturn() throws Exception {
        String pid = publish(1, "SHIPPING");
        String id = call(post("/customer/buy-orders"), customer, order(pid, "HOME_DELIVERY", "a"), 200).get("id").asText();
        call(post("/customer/buy-orders"), customer2, order(pid, "HOME_DELIVERY", "b"), 409); // sold out
        // Stock is held, not sold, until the order is handed over.
        assertEquals("RESERVED", call(get("/shop/marketplace/products/" + pid), owner, null, 200).get("status").asText());

        call(post("/shop/buy-orders/" + id + "/confirm"), owner, null, 200);
        call(post("/shop/buy-orders/" + id + "/assign"), owner, Map.of("staffUserId", staffId.toString()), 200);
        call(post("/staff/buy-orders/" + id + "/decline"), staff, null, 200);
        call(post("/shop/buy-orders/" + id + "/assign"), owner, Map.of("staffUserId", staffId.toString()), 200); // reassign
        call(post("/staff/buy-orders/" + id + "/accept"), staff, null, 200);
        call(post("/staff/buy-orders/" + id + "/fail"), staff, Map.of(), 400);
        call(post("/staff/buy-orders/" + id + "/fail"), staff, Map.of("reason", "Customer not reachable"), 200);
        call(post("/shop/buy-orders/" + id + "/return-received"), owner, null, 200);
        JsonNode p = call(get("/shop/marketplace/products/" + pid), owner, null, 200);
        assertEquals(0, p.get("soldQuantity").asInt());
        assertEquals("ACTIVE", p.get("status").asText());
    }

    @Test
    void visitShopNeedsInStorePaymentAndOtp() throws Exception {
        String pid = publish(3, "PICKUP");
        call(post("/customer/buy-orders"), customer, order(pid, "HOME_DELIVERY", "h"), 409); // no delivery
        JsonNode o = call(post("/customer/buy-orders"), customer, order(pid, "VISIT_SHOP", "v"), 200);
        String id = o.get("id").asText();
        call(post("/shop/buy-orders/" + id + "/assign"), owner, Map.of("staffUserId", staffId.toString()), 409);
        call(post("/shop/buy-orders/" + id + "/handover"), owner, Map.of("amountCollected", 52999, "otp", o.get("handoverOtp").asText()), 409);
        call(post("/shop/buy-orders/" + id + "/confirm"), owner, null, 200);
        call(post("/shop/buy-orders/" + id + "/handover"), owner, Map.of("amountCollected", 52999, "otp", "0000x"), 400);
        assertEquals("COMPLETED", call(post("/shop/buy-orders/" + id + "/handover"), owner,
                Map.of("amountCollected", 52999, "otp", o.get("handoverOtp").asText(), "paymentRef", "CASH"), 200).get("status").asText());
        assertEquals(1, call(get("/shop/buy-orders"), owner, null, 200).size());

        // reject releases stock
        String id2 = call(post("/customer/buy-orders"), customer2, order(pid, "VISIT_SHOP", "v2"), 200).get("id").asText();
        call(post("/shop/buy-orders/" + id2 + "/reject"), owner, Map.of("reason", "Out of stock"), 200);
        assertEquals(1, call(get("/shop/marketplace/products/" + pid), owner, null, 200).get("soldQuantity").asInt());
    }

    // ---------- handover OTP attempt limit ----------

    private String confirmedVisitOrder(String key) throws Exception {
        String pid = publish(1, "PICKUP");
        String id = call(post("/customer/buy-orders"), customer, order(pid, "VISIT_SHOP", key), 200).get("id").asText();
        call(post("/shop/buy-orders/" + id + "/confirm"), owner, null, 200);
        return id;
    }

    private Map<String, Object> handover(String otp) { return Map.of("amountCollected", 52999, "otp", otp, "paymentRef", "CASH"); }

    private String realOtp(String id) {
        return jdbc.queryForObject("SELECT handover_otp FROM marketplace_orders WHERE id = ?", String.class, UUID.fromString(id));
    }

    private int attempts(String id) {
        return jdbc.queryForObject("SELECT handover_otp_failed_attempts FROM marketplace_orders WHERE id = ?", Integer.class, UUID.fromString(id));
    }

    @Test
    void handoverOtpWrongAttemptsLockThenExpireAndSingleUse() throws Exception {
        String id = confirmedVisitOrder("otp1");
        String otp = realOtp(id);
        String url = "/shop/buy-orders/" + id + "/handover";
        for (int i = 1; i <= 4; i++) {
            assertEquals("Invalid customer OTP", call(post(url), owner, handover("99999x"), 400).get("message").asText());
            assertEquals(i, attempts(id)); // counted and persisted despite the error
        }
        JsonNode locked = call(post(url), owner, handover("99999x"), 429); // 5th wrong try locks
        assertEquals("Too many incorrect OTP attempts. Try again in 15 minutes.", locked.get("message").asText());
        call(post(url), owner, handover(otp), 429); // even the right OTP is refused while locked
        now.set(now.get().plus(java.time.Duration.ofMinutes(14)));
        assertEquals("Too many incorrect OTP attempts. Try again in 1 minute.", call(post(url), owner, handover(otp), 429).get("message").asText());

        now.set(now.get().plus(java.time.Duration.ofMinutes(1)).plusSeconds(1)); // lock expired
        call(post(url), owner, handover("99999x"), 400);
        assertEquals(1, attempts(id)); // fresh window after expiry
        assertEquals("COMPLETED", call(post(url), owner, handover(otp), 200).get("status").asText());
        assertEquals(0, attempts(id)); // reset on success
        assertEquals(null, realOtp(id)); // consumed
        assertEquals("COMPLETED", call(post(url), owner, handover(otp), 200).get("status").asText()); // idempotent replay
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM marketplace_order_events WHERE order_id = ? AND status = 'COMPLETED'",
                Integer.class, UUID.fromString(id)));
    }

    @Test
    void concurrentWrongOtpsCannotExceedLimit() throws Exception {
        String id = confirmedVisitOrder("otp2");
        String url = "/shop/buy-orders/" + id + "/handover";
        var pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            List<java.util.concurrent.Future<Integer>> rs = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                rs.add(pool.submit(() -> {
                    var req = post(url).header("Authorization", owner).contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(handover("99999x")));
                    return mvc.perform(req).andReturn().getResponse().getStatus();
                }));
            }
            int wrong = 0, lockedCount = 0;
            for (var f : rs) { int s = f.get(); if (s == 400) wrong++; else if (s == 429) lockedCount++; }
            assertEquals(4, wrong);      // only 4 plain rejections ...
            assertEquals(16, lockedCount); // ... the 5th locks and everything after is refused
        } finally { pool.shutdownNow(); }
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM marketplace_orders WHERE id = ? AND handover_otp_locked_until IS NOT NULL",
                Integer.class, UUID.fromString(id)));
        call(post(url), owner, handover(realOtp(id)), 429);
    }

    // ---------- delivery assignment attendance ----------

    @Test
    void assignRequiresCheckedInEmployee() throws Exception {
        String pid = publish(1, "SHIPPING");
        String id = call(post("/customer/buy-orders"), customer, order(pid, "HOME_DELIVERY", "att"), 200).get("id").asText();
        call(post("/shop/buy-orders/" + id + "/confirm"), owner, null, 200);
        org.mockito.Mockito.doThrow(new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.CONFLICT,
                        com.repairshop.saas.common.notify.EmployeeAttendance.MESSAGE))
                .when(attendanceGate).requireCheckedIn(shopA, staffId);
        assertEquals(com.repairshop.saas.common.notify.EmployeeAttendance.MESSAGE,
                call(post("/shop/buy-orders/" + id + "/assign"), owner, Map.of("staffUserId", staffId.toString()), 409).get("message").asText());
        org.mockito.Mockito.reset(attendanceGate); // now checked in
        assertEquals("ASSIGNED", call(post("/shop/buy-orders/" + id + "/assign"), owner, Map.of("staffUserId", staffId.toString()), 200)
                .get("status").asText());
        org.mockito.Mockito.verify(attendanceGate).requireCheckedIn(shopA, staffId);
    }

    // ---------- employee pickup PIN / delivery OTP attempt limits ----------

    private String acceptedHomeOrder(String key) throws Exception {
        String pid = publish(1, "SHIPPING");
        String id = call(post("/customer/buy-orders"), customer, order(pid, "HOME_DELIVERY", key), 200).get("id").asText();
        call(post("/shop/buy-orders/" + id + "/confirm"), owner, null, 200);
        call(post("/shop/buy-orders/" + id + "/assign"), owner, Map.of("staffUserId", staffId.toString()), 200);
        call(post("/staff/buy-orders/" + id + "/accept"), staff, null, 200);
        return id;
    }

    private String outForDelivery(String key) throws Exception {
        String id = acceptedHomeOrder(key);
        call(post("/staff/buy-orders/" + id + "/pickup"), staff, pinBody(col(id, "pickup_pin", String.class)), 200);
        call(post("/staff/buy-orders/" + id + "/start-delivery"), staff, null, 200);
        return id;
    }

    private static Map<String, Object> pinBody(String pin) { return Map.of("productVerified", true, "pin", pin); }

    private static Map<String, Object> deliverBody(Object amount, String otp) {
        return Map.of("amountCollected", amount, "otp", otp, "photos", List.of("https://cdn.neargfix.com/d1.jpg"));
    }

    private <T> T col(String id, String column, Class<T> type) {
        return jdbc.queryForObject("SELECT " + column + " FROM marketplace_orders WHERE id = ?", type, UUID.fromString(id));
    }

    private int events(String id, String status) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM marketplace_order_events WHERE order_id = ? AND status = ?",
                Integer.class, UUID.fromString(id), status);
    }

    private String wrongPin(String id) { return "0000".equals(col(id, "pickup_pin", String.class)) ? "1111" : "0000"; }

    @Test
    void pickupPinWrongAttemptsLockThenExpireResetAndSingleUse() throws Exception {
        String id = acceptedHomeOrder("pin1");
        String pin = col(id, "pickup_pin", String.class);
        String wrong = wrongPin(id);
        String url = "/staff/buy-orders/" + id + "/pickup";
        for (int i = 1; i <= 4; i++) {
            assertEquals("Invalid pickup PIN (" + (5 - i) + " tries left)", call(post(url), staff, pinBody(wrong), 400).get("message").asText());
            assertEquals(i, col(id, "pickup_pin_failed_attempts", Integer.class)); // persisted despite the error
        }
        assertEquals("Too many incorrect PIN attempts. Try again in 15 minutes.", call(post(url), staff, pinBody(wrong), 429).get("message").asText());
        call(post(url), staff, pinBody(pin), 429); // right PIN refused while locked
        now.set(now.get().plus(java.time.Duration.ofMinutes(14)));
        assertEquals("Too many incorrect PIN attempts. Try again in 1 minute.", call(post(url), staff, pinBody(pin), 429).get("message").asText());

        now.set(now.get().plus(java.time.Duration.ofMinutes(1)).plusSeconds(1)); // lock expired
        call(post(url), staff, pinBody(wrong), 400);
        assertEquals(1, col(id, "pickup_pin_failed_attempts", Integer.class)); // fresh window
        call(post(url), staff, Map.of("productVerified", false, "pin", wrong), 400); // product check is not a PIN attempt
        assertEquals(1, col(id, "pickup_pin_failed_attempts", Integer.class));
        assertEquals("PICKED_UP", call(post(url), staff, pinBody(pin), 200).get("status").asText());
        assertEquals(0, col(id, "pickup_pin_failed_attempts", Integer.class)); // reset on success
        assertEquals(null, col(id, "pickup_pin", String.class)); // consumed
        assertEquals("PICKED_UP", call(post(url), staff, pinBody(pin), 200).get("status").asText()); // idempotent replay
        assertEquals(1, events(id, "PICKED_UP"));
    }

    @Test
    void reassignmentIssuesNewPinAndClearsPinLock() throws Exception {
        String id = acceptedHomeOrder("pin2");
        String url = "/staff/buy-orders/" + id + "/pickup";
        String wrong = wrongPin(id);
        for (int i = 0; i < 4; i++) call(post(url), staff, pinBody(wrong), 400);
        call(post(url), staff, pinBody(wrong), 429);
        call(post("/shop/buy-orders/" + id + "/assign"), owner, Map.of("staffUserId", staffId.toString()), 200);
        assertEquals(0, col(id, "pickup_pin_failed_attempts", Integer.class));
        assertEquals(null, col(id, "pickup_pin_locked_until", java.sql.Timestamp.class));
    }

    @Test
    void deliveryOtpWrongAttemptsLockThenExpireResetAndSingleUse() throws Exception {
        String id = outForDelivery("dotp1");
        String otp = realOtp(id);
        String url = "/staff/buy-orders/" + id + "/deliver";
        call(post(url), staff, deliverBody(100, "9999x"), 400); // short payment: not an OTP attempt
        assertEquals(0, col(id, "delivery_otp_failed_attempts", Integer.class));
        for (int i = 1; i <= 4; i++) {
            assertEquals("Invalid customer OTP", call(post(url), staff, deliverBody(52999, "9999x"), 400).get("message").asText());
            assertEquals(i, col(id, "delivery_otp_failed_attempts", Integer.class));
        }
        assertEquals("Too many incorrect OTP attempts. Try again in 15 minutes.",
                call(post(url), staff, deliverBody(52999, "9999x"), 429).get("message").asText());
        call(post(url), staff, deliverBody(52999, otp), 429);
        call(post(url), staff, deliverBody(100, otp), 429); // lock checked before anything else
        now.set(now.get().plus(java.time.Duration.ofMinutes(15)).plusSeconds(1));
        call(post(url), staff, deliverBody(52999, "9999x"), 400);
        assertEquals(1, col(id, "delivery_otp_failed_attempts", Integer.class));
        // correct OTP but no photo: rejected, not counted, OTP not consumed
        call(post(url), staff, Map.of("amountCollected", 52999, "otp", otp), 400);
        assertEquals(1, col(id, "delivery_otp_failed_attempts", Integer.class));
        assertEquals(otp, realOtp(id));
        assertEquals("DELIVERED", call(post(url), staff, deliverBody(52999, otp), 200).get("status").asText());
        assertEquals(0, col(id, "delivery_otp_failed_attempts", Integer.class));
        assertEquals(null, realOtp(id)); // single use
        assertEquals("DELIVERED", call(post(url), staff, deliverBody(52999, otp), 200).get("status").asText()); // idempotent
        assertEquals(1, events(id, "DELIVERED"));
        assertEquals("PAID", call(get("/customer/buy-orders/" + id), customer, null, 200).get("paymentStatus").asText());
    }

    private int[] hammer(String url, String auth, Object body, int threads) throws Exception {
        var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
        var start = new java.util.concurrent.CountDownLatch(1);
        try {
            List<java.util.concurrent.Future<Integer>> rs = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                rs.add(pool.submit(() -> {
                    start.await();
                    var req = post(url).header("Authorization", auth).contentType(MediaType.APPLICATION_JSON)
                            .content(json.writeValueAsString(body));
                    return mvc.perform(req).andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
            int[] counts = new int[600];
            for (var f : rs) counts[f.get()]++;
            return counts;
        } finally { pool.shutdownNow(); }
    }

    @Test
    void concurrentWrongPinsCannotExceedLimit() throws Exception {
        String id = acceptedHomeOrder("pinc");
        int[] c = hammer("/staff/buy-orders/" + id + "/pickup", staff, pinBody(wrongPin(id)), 20);
        assertEquals(4, c[400]);
        assertEquals(16, c[429]);
        call(post("/staff/buy-orders/" + id + "/pickup"), staff, pinBody(col(id, "pickup_pin", String.class)), 429);
    }

    @Test
    void concurrentCorrectPinPicksUpOnce() throws Exception {
        String id = acceptedHomeOrder("pinok");
        int[] c = hammer("/staff/buy-orders/" + id + "/pickup", staff, pinBody(col(id, "pickup_pin", String.class)), 20);
        assertEquals(20, c[200]); // one transition + idempotent replays
        assertEquals(1, events(id, "PICKED_UP"));
        assertEquals(null, col(id, "pickup_pin", String.class));
    }

    @Test
    void concurrentWrongDeliveryOtpsCannotExceedLimit() throws Exception {
        String id = outForDelivery("dotpc");
        int[] c = hammer("/staff/buy-orders/" + id + "/deliver", staff, deliverBody(52999, "9999x"), 20);
        assertEquals(4, c[400]);
        assertEquals(16, c[429]);
        call(post("/staff/buy-orders/" + id + "/deliver"), staff, deliverBody(52999, realOtp(id)), 429);
    }

    @Test
    void concurrentCorrectDeliveryOtpDeliversOnce() throws Exception {
        String id = outForDelivery("dotpok");
        int[] c = hammer("/staff/buy-orders/" + id + "/deliver", staff, deliverBody(52999, realOtp(id)), 20);
        assertEquals(20, c[200]);
        assertEquals(1, events(id, "DELIVERED"));
        assertEquals(null, realOtp(id));
    }

    // ---- Enquiry confirm shares the buy-order stock model: available = quantity - soldQuantity ----

    private String acceptedEnquiry(String pid, String buyer, int qty) throws Exception {
        Map<String, Object> b = new HashMap<>();
        b.put("kind", "PURCHASE_REQUEST");
        b.put("quantity", qty);
        String id = call(post("/customer/marketplace/products/" + pid + "/enquiries"), buyer, b, 200).get("id").asText();
        call(post("/shop/marketplace/enquiries/" + id + "/accept"), owner, null, 200);
        return id;
    }

    private JsonNode confirmEnquiry(String id, int expected) throws Exception {
        return call(post("/shop/marketplace/enquiries/" + id + "/confirm"), owner, Map.of("fulfilment", "SHIPPING"), expected);
    }

    private JsonNode listing(String pid) throws Exception {
        return call(get("/shop/marketplace/products/" + pid), owner, null, 200);
    }

    private static String newCustomer() { return token(UUID.randomUUID(), null, "CUSTOMER", null); }

    @Test
    void enquiryConfirmToZeroSellsOutAndBuyOrderIsRefused() throws Exception {
        String pid = publish(2, "SHIPPING");
        String other = acceptedEnquiry(pid, customer2, 1);
        confirmEnquiry(acceptedEnquiry(pid, customer, 2), 200);
        JsonNode p = listing(pid);
        assertEquals(2, p.get("quantity").asInt());
        assertEquals(2, p.get("soldQuantity").asInt());
        assertEquals(0, p.get("availableQuantity").asInt());
        assertEquals("SOLD", p.get("status").asText());
        assertEquals("CANCELLED", call(get("/shop/marketplace/enquiries/" + other), owner, null, 200).get("status").asText());
        call(post("/customer/buy-orders"), newCustomer(), order(pid, "HOME_DELIVERY", "after-sold"), 409);
    }

    @Test
    void partialEnquiryConfirmLeavesRemainingStockForBuyOrders() throws Exception {
        String pid = publish(5, "SHIPPING");
        confirmEnquiry(acceptedEnquiry(pid, customer, 1), 200);
        JsonNode p = listing(pid);
        assertEquals("ACTIVE", p.get("status").asText());
        assertEquals(5, p.get("quantity").asInt());
        assertEquals(1, p.get("soldQuantity").asInt());
        assertEquals(4, p.get("availableQuantity").asInt());
        Map<String, Object> five = order(pid, "HOME_DELIVERY", "too-many");
        five.put("quantity", 5);
        call(post("/customer/buy-orders"), newCustomer(), five, 409);
        Map<String, Object> four = order(pid, "HOME_DELIVERY", "rest");
        four.put("quantity", 4);
        call(post("/customer/buy-orders"), newCustomer(), four, 200);
        p = listing(pid);
        assertEquals(5, p.get("soldQuantity").asInt());
        assertEquals(0, p.get("availableQuantity").asInt());
        assertEquals("RESERVED", p.get("status").asText());
    }

    @Test
    void doubleConfirmDeductsOnce() throws Exception {
        String pid = publish(3, "SHIPPING");
        String id = acceptedEnquiry(pid, customer, 1);
        confirmEnquiry(id, 200);
        confirmEnquiry(id, 409);
        assertEquals(1, listing(pid).get("soldQuantity").asInt());
    }

    @Test
    void concurrentConfirmsOfSameEnquiryDeductOnce() throws Exception {
        String pid = publish(3, "SHIPPING");
        String id = acceptedEnquiry(pid, customer, 1);
        int[] c = hammer("/shop/marketplace/enquiries/" + id + "/confirm", owner, Map.of("fulfilment", "SHIPPING"), 10);
        assertEquals(1, c[200]);
        assertEquals(9, c[409]);
        JsonNode p = listing(pid);
        assertEquals(1, p.get("soldQuantity").asInt());
        assertEquals(2, p.get("availableQuantity").asInt());
    }

    @Test
    void concurrentConfirmsOnLastUnitSellOnlyOnce() throws Exception {
        String pid = publish(1, "SHIPPING");
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 6; i++) ids.add(acceptedEnquiry(pid, newCustomer(), 1));
        var pool = java.util.concurrent.Executors.newFixedThreadPool(ids.size());
        var start = new java.util.concurrent.CountDownLatch(1);
        int[] counts = new int[600];
        try {
            List<java.util.concurrent.Future<Integer>> rs = new ArrayList<>();
            for (String id : ids) {
                rs.add(pool.submit(() -> {
                    start.await();
                    var req = post("/shop/marketplace/enquiries/" + id + "/confirm").header("Authorization", owner)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"fulfilment\":\"SHIPPING\"}");
                    return mvc.perform(req).andReturn().getResponse().getStatus();
                }));
            }
            start.countDown();
            for (var f : rs) counts[f.get()]++;
        } finally { pool.shutdownNow(); }
        assertEquals(1, counts[200]);
        assertEquals(ids.size() - 1, counts[409]);
        JsonNode p = listing(pid);
        assertEquals(1, p.get("soldQuantity").asInt());
        assertEquals(0, p.get("availableQuantity").asInt());
        assertEquals("SOLD", p.get("status").asText());
    }
}
