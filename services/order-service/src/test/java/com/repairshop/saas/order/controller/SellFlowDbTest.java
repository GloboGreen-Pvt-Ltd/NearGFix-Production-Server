package com.repairshop.saas.order.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.repairshop.saas.order.config.ListingSyncReconciler;
import com.repairshop.saas.order.dto.SellOrderDtos;
import com.repairshop.saas.order.entity.SellOrder;
import com.repairshop.saas.order.entity.SellOrderQuotation;
import com.repairshop.saas.order.exception.ConflictException;
import com.repairshop.saas.order.repository.SellOrderQuotationRepository;
import com.repairshop.saas.order.repository.SellOrderRepository;
import com.repairshop.saas.order.security.TpinGuard;
import com.repairshop.saas.order.support.ShopSchedule;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

/**
 * Regression tests on an isolated Postgres (TEST_PG_URL): handover TPIN + failure/retry (scenario P),
 * duplicate payout retry (J/M), concurrent quote acceptance (H), listing sync/uniqueness (F/G), schedule rules.
 */
class SellFlowDbTest {
    static DriverManagerDataSource ds;
    static JdbcTemplate jdbc;

    @BeforeAll
    static void db() {
        String url = System.getenv("TEST_PG_URL");
        assumeTrue(url != null && !url.isBlank(), "TEST_PG_URL not set");
        ds = new DriverManagerDataSource(url);
        jdbc = new JdbcTemplate(ds);
        for (String col : new String[] {"inspection_json TEXT", "handover_json TEXT", "received_at TIMESTAMPTZ"}) {
            jdbc.execute("ALTER TABLE sell_orders ADD COLUMN IF NOT EXISTS " + col);
        }
    }

    UUID shop;
    UUID customer;
    UUID order;

    @BeforeEach
    void seed() {
        shop = UUID.randomUUID();
        customer = UUID.randomUUID();
        order = UUID.randomUUID();
        jdbc.update("INSERT INTO shops (id, slug, name) VALUES (?, ?, 'Test Shop')", shop, "t-" + shop);
        jdbc.update("INSERT INTO customer_users (id) VALUES (?)", customer);
    }

    /** Controller with real JDBC, real ObjectMapper and Mockito mocks for every other collaborator. */
    static <T> T build(Class<T> cls, Map<Class<?>, Object> given) throws Exception {
        T c = Mockito.mock(cls, withSettings().defaultAnswer(CALLS_REAL_METHODS));
        for (Field f : cls.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
            f.setAccessible(true);
            Object v = given.containsKey(f.getType()) ? given.get(f.getType())
                    : f.getType() == JdbcTemplate.class ? jdbc
                    : f.getType() == ObjectMapper.class ? new ObjectMapper().findAndRegisterModules()
                    : f.getType() == String.class || f.getType() == Boolean.class ? null
                    : Mockito.mock(f.getType());
            if (v != null) f.set(c, v);
        }
        return c;
    }

    String sellNo() { return "SL-" + order.toString().substring(0, 8); }

    SellOrder entity(String status) {
        return SellOrder.builder().id(order).customerUserId(customer).shopId(shop).sellNumber(sellNo()).status(status)
                .finalPrice(new BigDecimal("10000")).build();
    }

    SellOrderRepository liveRepo() {
        SellOrderRepository sellRepo = mock(SellOrderRepository.class);
        when(sellRepo.findById(order)).thenAnswer(a -> Optional.of(entity(
                jdbc.queryForObject("SELECT status FROM sell_orders WHERE id = ?", String.class, order))));
        return sellRepo;
    }

    MockHttpServletRequest shopReq() {
        MockHttpServletRequest r = new MockHttpServletRequest("POST", "/sell-orders/shop-purchases/" + order + "/receive");
        r.setAttribute("shopId", shop.toString());
        r.setAttribute("roles", List.of("SHOP_OWNER"));
        return r;
    }

    // ── Scenario P: internal handover failure / retry never touches the customer's completed sale ──
    @Test
    void handoverNeedsTpinAndNeverReopensCustomerSale() throws Exception {
        jdbc.update("INSERT INTO sell_orders (id, customer_user_id, sell_number, shop_id, status, final_price, revision_status, picked_up_at, "
                        + "payout_recorded_at, payout_amount, payout_confirmed_at, completed_at) "
                        + "VALUES (?, ?, ?, ?, 'PICKED_UP', 10000, 'SHOP_CONFIRMED', now(), now(), 10000, now(), now())",
                order, customer, sellNo(), shop);
        TpinGuard tpin = build(TpinGuard.class, Map.of());
        ShopPurchaseController c = build(ShopPurchaseController.class, Map.of(SellOrderRepository.class, liveRepo(), TpinGuard.class, tpin));
        ShopPurchaseController.ReceiveRequest body = new ShopPurchaseController.ReceiveRequest(null, true, true);

        // 1. Handover without TPIN → refused; custody unchanged; the customer still reads COMPLETED.
        ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> c.receive(shopReq(), order, body));
        assertEquals(403, e.getStatusCode().value());
        Map<String, Object> r = jdbc.queryForMap("SELECT * FROM sell_orders WHERE id = ?", order);
        assertNull(r.get("received_at"));
        assertEquals("COMPLETED", SellOrderController.customerStatus((String) r.get("status"), r.get("completed_at"), r.get("payout_recorded_at")));

        // 2. Retry with a consumed TPIN → purchase completed, TPIN reference audited, no new customer prompt.
        MockHttpServletRequest ok = shopReq();
        UUID tpinId = UUID.randomUUID();
        ok.setAttribute(TpinGuard.CONSUMED_ATTR, tpinId);
        c.receive(ok, order, body);
        r = jdbc.queryForMap("SELECT * FROM sell_orders WHERE id = ?", order);
        assertEquals("COMPLETED", r.get("status"));
        assertNotNull(r.get("received_at"));
        assertTrue(String.valueOf(r.get("handover_json")).contains(tpinId.toString()));
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM customer_notifications WHERE booking_id = ? AND status_key = 'SELL_PAYOUT_SENT'",
                Integer.class, order));

        // 3. Repeated tap → idempotent (no second receipt).
        Object receivedAt = r.get("received_at");
        c.receive(ok, order, body);
        assertEquals(receivedAt, jdbc.queryForMap("SELECT received_at FROM sell_orders WHERE id = ?", order).get("received_at"));
    }

    // ── J / M: a payout retry never records a second payment ──
    @Test
    void shopPayoutRetryIsIdempotent() throws Exception {
        jdbc.update("INSERT INTO sell_orders (id, customer_user_id, sell_number, shop_id, status, final_price) VALUES (?, ?, ?, ?, 'PRICE_CONFIRMED', 10000)",
                order, customer, sellNo(), shop);
        ShopPurchaseController c = build(ShopPurchaseController.class, Map.of(SellOrderRepository.class, liveRepo()));
        c.payout(shopReq(), order, new ShopPurchaseController.PayoutRequest("CASH", null, null));
        Object first = jdbc.queryForMap("SELECT payout_recorded_at FROM sell_orders WHERE id = ?", order).get("payout_recorded_at");
        assertNotNull(first);
        c.payout(shopReq(), order, new ShopPurchaseController.PayoutRequest("UPI", null, "UTR999999")); // retry / double tap
        Map<String, Object> r = jdbc.queryForMap("SELECT payout_recorded_at, payout_method FROM sell_orders WHERE id = ?", order);
        assertEquals(first, r.get("payout_recorded_at"));
        assertEquals("CASH", r.get("payout_method"));
    }

    // ── H: two devices accept different quotes at the same moment → exactly one wins ──
    @Test
    void concurrentQuoteAcceptanceAllowsOnlyOne() throws Exception {
        jdbc.update("INSERT INTO sell_orders (id, customer_user_id, sell_number, status) VALUES (?, ?, ?, 'AWAITING_QUOTATION')", order, customer, sellNo());
        SellOrder s = SellOrder.builder().id(order).customerUserId(customer).sellNumber(sellNo()).status("AWAITING_QUOTATION").build();
        List<SellOrderQuotation> quotes = List.of(
                SellOrderQuotation.builder().id(UUID.randomUUID()).sellOrderId(order).shopId(shop).quotationPrice(new BigDecimal("9000")).status("PROPOSED").build(),
                SellOrderQuotation.builder().id(UUID.randomUUID()).sellOrderId(order).shopId(UUID.randomUUID()).quotationPrice(new BigDecimal("9500")).status("PROPOSED").build());
        SellOrderRepository sellRepo = mock(SellOrderRepository.class);
        when(sellRepo.findById(order)).thenReturn(Optional.of(s));
        SellOrderQuotationRepository quoteRepo = mock(SellOrderQuotationRepository.class);
        when(quoteRepo.findBySellOrderId(order)).thenReturn(quotes);
        com.repairshop.saas.order.repository.ShopNotificationRepository notes = mock(com.repairshop.saas.order.repository.ShopNotificationRepository.class);
        when(notes.save(org.mockito.ArgumentMatchers.any())).thenAnswer(i -> i.getArgument(0));
        SellOrderController c = build(SellOrderController.class, Map.of(SellOrderRepository.class, sellRepo,
                SellOrderQuotationRepository.class, quoteRepo, com.repairshop.saas.order.repository.ShopNotificationRepository.class, notes));
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        CountDownLatch locked = new CountDownLatch(1);
        AtomicInteger wins = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        UUID cust = customer;
        UUID ord = order;
        Future<?> a = pool.submit(() -> tx.executeWithoutResult(st -> {
            jdbc.queryForList("SELECT id FROM sell_orders WHERE id = ? FOR UPDATE", ord); // hold the row while B starts
            locked.countDown();
            pause(400);
            accept(c, cust, ord, quotes.get(0).getId(), wins, conflicts);
        }));
        Future<?> b = pool.submit(() -> {
            awaitLatch(locked);
            tx.executeWithoutResult(st -> accept(c, cust, ord, quotes.get(1).getId(), wins, conflicts));
        });
        a.get(30, TimeUnit.SECONDS);
        b.get(30, TimeUnit.SECONDS);
        pool.shutdown();
        assertEquals(1, wins.get());
        assertEquals(1, conflicts.get());
        assertEquals(1, quotes.stream().filter(q -> "ACCEPTED".equals(q.getStatus())).count());
    }

    static void accept(SellOrderController c, UUID customer, UUID order, UUID quoteId, AtomicInteger wins, AtomicInteger conflicts) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setAttribute("userId", customer.toString());
        SellOrderDtos.ChooseQuotationRequest body = new SellOrderDtos.ChooseQuotationRequest();
        body.setQuotationId(quoteId);
        try {
            c.choose(r, order, body);
            wins.incrementAndGet();
        } catch (ConflictException e) {
            conflicts.incrementAndGet();
        }
    }

    static void pause(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { throw new IllegalStateException(e); }
    }

    static void awaitLatch(CountDownLatch l) {
        try { l.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new IllegalStateException(e); }
    }

    // ── F / G: listing reconciler + one live listing per sell order ──
    @Test
    void listingReconcilerClosesStaleListingsAndUniqueIndexHolds() {
        jdbc.execute("CREATE UNIQUE INDEX IF NOT EXISTS ux_listing_live_sell_order ON marketplace_listings (sell_order_id) "
                + "WHERE sell_order_id IS NOT NULL AND status IN ('AVAILABLE', 'RESERVED')");
        jdbc.update("INSERT INTO sell_orders (id, customer_user_id, sell_number, status) VALUES (?, ?, ?, 'CANCELLED')", order, customer, sellNo());
        UUID listing = UUID.randomUUID();
        jdbc.update("INSERT INTO marketplace_listings (id, seller_type, seller_id, product_name, expected_price, status, sell_order_id) "
                + "VALUES (?, 'CUSTOMER', ?, 'Phone', 5000, 'AVAILABLE', ?)", listing, customer, order);
        assertThrows(Exception.class, () -> jdbc.update("INSERT INTO marketplace_listings (id, seller_type, seller_id, product_name, expected_price, status, sell_order_id) "
                + "VALUES (?, 'CUSTOMER', ?, 'Phone', 5000, 'RESERVED', ?)", UUID.randomUUID(), customer, order));
        ListingSyncReconciler rec = new ListingSyncReconciler(jdbc);
        assertTrue(rec.reconcileOnce()[0] >= 1);
        assertEquals("CANCELLED", jdbc.queryForObject("SELECT status FROM marketplace_listings WHERE id = ?", String.class, listing));
        rec.reconcileOnce(); // idempotent
        assertEquals(0, jdbc.queryForObject("SELECT count(*) FROM marketplace_listings WHERE sell_order_id = ? AND status IN ('AVAILABLE','RESERVED')",
                Integer.class, order));
    }

    // ── Scheduling: shop working days / hours and slot capacity ──
    @Test
    void scheduleUsesShopHoursAndCapacity() {
        jdbc.update("UPDATE shops SET working_days = 'MON_SAT', opening_time = '09:00 AM', closing_time = '07:00 PM' WHERE id = ?", shop);
        LocalDate sunday = LocalDate.now().with(TemporalAdjusters.next(DayOfWeek.SUNDAY));
        LocalDate monday = sunday.plusDays(1);
        UUID other = UUID.randomUUID();
        assertThrows(IllegalArgumentException.class, () -> ShopSchedule.validate(jdbc, shop, other, sunday, LocalTime.of(10, 0), LocalTime.of(12, 0)));
        assertThrows(IllegalArgumentException.class, () -> ShopSchedule.validate(jdbc, shop, other, monday, LocalTime.of(18, 0), LocalTime.of(20, 0)));
        ShopSchedule.validate(jdbc, shop, other, monday, LocalTime.of(10, 0), LocalTime.of(12, 0));
        jdbc.update("INSERT INTO shop_pickup_slots (shop_id, start_time, end_time, capacity) VALUES (?, '09:00', '19:00', 1)", shop);
        jdbc.update("INSERT INTO sell_orders (id, customer_user_id, sell_number, shop_id, status, pickup_date, pickup_slot_start) "
                + "VALUES (?, ?, ?, ?, 'PICKUP_SCHEDULED', ?, '10:00')", order, customer, sellNo(), shop, java.sql.Date.valueOf(monday));
        assertThrows(IllegalArgumentException.class, () -> ShopSchedule.validate(jdbc, shop, other, monday, LocalTime.of(10, 0), LocalTime.of(12, 0)));
        ShopSchedule.validate(jdbc, shop, order, monday, LocalTime.of(10, 0), LocalTime.of(12, 0)); // its own booking doesn't count
    }
}
