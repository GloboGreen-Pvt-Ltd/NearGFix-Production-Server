package com.repairshop.saas.ticket.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.repairshop.saas.common.notify.PartnerNotifications;
import com.repairshop.saas.ticket.entity.Technician;
import com.repairshop.saas.ticket.repository.TechnicianRepository;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Regression (scenario A / doorstep completion): the employee's collection completes the CUSTOMER's sale —
 * approved price, exact payment, OTP + inspection — independently of the later shop handover; repeat taps are
 * idempotent; a mismatched payment or an unapproved price is refused. Runs on an isolated DB (TEST_PG_URL).
 */
class SellPickupCompletionDbTest {
    static JdbcTemplate jdbc;

    @BeforeAll
    static void db() {
        String url = System.getenv("TEST_PG_URL");
        assumeTrue(url != null && !url.isBlank(), "TEST_PG_URL not set");
        jdbc = new JdbcTemplate(new DriverManagerDataSource(url));
    }

    UUID shop, customer, techId, order;
    SellPickupController c;
    MockHttpServletRequest req;

    @BeforeEach
    void setUp() {
        shop = UUID.randomUUID(); customer = UUID.randomUUID(); techId = UUID.randomUUID(); order = UUID.randomUUID();
        UUID techUser = UUID.randomUUID();
        jdbc.update("INSERT INTO shops (id, slug, name) VALUES (?, ?, 'Test Shop')", shop, "t-" + shop);
        jdbc.update("INSERT INTO customer_users (id) VALUES (?)", customer);
        Technician me = mock(Technician.class);
        when(me.getId()).thenReturn(techId);
        when(me.getShopId()).thenReturn(shop);
        when(me.getName()).thenReturn("Ravi");
        TechnicianRepository repo = mock(TechnicianRepository.class);
        when(repo.findByShopIdAndUserId(any(), any())).thenReturn(Optional.of(me));
        c = new SellPickupController(repo, jdbc, new ObjectMapper(), mock(PartnerNotifications.class));
        req = new MockHttpServletRequest();
        req.setAttribute("shopId", shop.toString());
        req.setAttribute("userId", techUser.toString());
    }

    void order(String revision, BigDecimal paid) {
        String no = "SL-" + order.toString().substring(0, 8);
        jdbc.update("INSERT INTO sell_orders (id, customer_user_id, sell_number, shop_id, status, final_price, revision_status, "
                + "pickup_otp_verified_at, pickup_inspected_at, payout_recorded_at, payout_amount, payout_method, assigned_pickup_person_id) "
                + "VALUES (?, ?, ?, ?, 'OUT_FOR_PICKUP', 10000, ?, now(), now(), now(), ?, 'UPI', ?)",
                order, customer, no, shop, revision, paid, techId);
        jdbc.update("INSERT INTO customer_orders (id, order_type, customer_user_id, order_number, status) VALUES (?, 'SELL', ?, ?, 'CONFIRMED')",
                UUID.randomUUID(), customer, no);
        jdbc.update("INSERT INTO marketplace_listings (id, seller_type, seller_id, product_name, expected_price, status, sell_order_id) "
                + "VALUES (?, 'CUSTOMER', ?, 'Phone', 10000, 'AVAILABLE', ?)", UUID.randomUUID(), customer, order);
    }

    ResponseEntity<Map<String, Object>> collect() {
        return c.status(req, order, new SellPickupController.StatusRequest("DEVICE_PICKED_UP", null, null, null, null));
    }

    Map<String, Object> row() { return jdbc.queryForMap("SELECT * FROM sell_orders WHERE id = ?", order); }

    @Test
    void collectionCompletesCustomerSaleAndIsIdempotent() {
        order("SHOP_CONFIRMED", new BigDecimal("10000"));
        assertEquals(200, collect().getStatusCode().value());
        Map<String, Object> r = row();
        assertEquals("PICKED_UP", r.get("status"));                 // internal custody state continues
        assertNotNull(r.get("completed_at"));                         // customer's sale is complete
        assertNotNull(r.get("payout_confirmed_at"));
        assertEquals("COMPLETED", jdbc.queryForObject("SELECT status FROM customer_orders WHERE order_number = ?", String.class, r.get("sell_number")));
        assertEquals("SOLD", jdbc.queryForObject("SELECT status FROM marketplace_listings WHERE sell_order_id = ?", String.class, order));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM customer_notifications WHERE booking_id = ? AND status_key = 'SELL_COMPLETED'", Integer.class, order));
        Object completedAt = r.get("completed_at");
        assertEquals(200, collect().getStatusCode().value());          // repeated tap / retry
        assertEquals(completedAt, row().get("completed_at"));
        assertEquals(1, jdbc.queryForObject("SELECT count(*) FROM customer_notifications WHERE booking_id = ? AND status_key = 'SELL_COMPLETED'", Integer.class, order));
    }

    @Test
    void mismatchedPaymentBlocksCollection() {
        order("SHOP_CONFIRMED", new BigDecimal("9000"));
        assertEquals(409, collect().getStatusCode().value());
        assertEquals("OUT_FOR_PICKUP", row().get("status"));
        assertNull(row().get("completed_at"));
    }

    // Scenario 9: a scheduled pickup can be accepted only from 5 minutes before its slot (server time).
    void assigned(java.time.LocalDateTime start) {
        String no = "SL-" + order.toString().substring(0, 8);
        jdbc.update("INSERT INTO sell_orders (id, customer_user_id, sell_number, shop_id, status, assigned_pickup_person_id, pickup_date, pickup_slot_start) "
                + "VALUES (?, ?, ?, ?, 'PICKUP_ASSIGNED', ?, ?, ?)", order, customer, no, shop, techId,
                java.sql.Date.valueOf(start.toLocalDate()), java.sql.Time.valueOf(start.toLocalTime().withSecond(0).withNano(0)));
    }

    @Test
    void scheduledPickupAcceptOpensFiveMinutesBefore() {
        java.time.LocalDateTime now = java.time.LocalDateTime.now(java.time.ZoneId.of("Asia/Kolkata"));
        assigned(now.plusMinutes(30));
        assertEquals(409, c.accept(req, order).getStatusCode().value());          // 30 min early → refused
        assertNull(row().get("pickup_accepted_at"));
        jdbc.update("UPDATE sell_orders SET pickup_slot_start = ? WHERE id = ?", java.sql.Time.valueOf(now.plusMinutes(3).toLocalTime().withSecond(0).withNano(0)), order);
        jdbc.update("UPDATE sell_orders SET pickup_date = ? WHERE id = ?", java.sql.Date.valueOf(now.plusMinutes(3).toLocalDate()), order);
        assertEquals(200, c.accept(req, order).getStatusCode().value());          // inside the 5-minute window
        assertNotNull(row().get("pickup_accepted_at"));
        assertEquals(200, c.accept(req, order).getStatusCode().value());          // repeat → idempotent
    }

    @Test
    void rejectedFinalPriceBlocksDoorstepPayment() {   // scenario I
        order("REJECTED", null);
        jdbc.update("UPDATE sell_orders SET payout_recorded_at = NULL, payout_amount = NULL WHERE id = ?", order);
        ResponseEntity<Map<String, Object>> r = c.payment(req, order, new SellPickupController.PaymentRequest("UPI", "UTR123456", "https://x/proof.jpg"));
        assertEquals(409, r.getStatusCode().value());
        assertNull(row().get("payout_recorded_at"));
        assertEquals(409, collect().getStatusCode().value());   // and no collection without payment
    }

    @Test
    void unapprovedPriceBlocksCollection() {
        order("SHOP_PENDING", new BigDecimal("10000"));
        assertEquals(409, collect().getStatusCode().value());
        assertNull(row().get("completed_at"));
    }
}
