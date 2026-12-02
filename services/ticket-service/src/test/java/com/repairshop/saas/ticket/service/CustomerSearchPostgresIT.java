package com.repairshop.saas.ticket.service;

import com.repairshop.saas.ticket.dto.CustomerResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Customer search: shop-level isolation + App User = completed Customer App login only.
 * Opt-in like ReServicePostgresIT: NGF_IT_DB_URL / NGF_IT_DB_USER / NGF_IT_DB_PASSWORD (never production).
 * Each test runs in a rolled-back transaction.
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import(CustomerService.class)
@EnabledIfEnvironmentVariable(named = "NGF_IT_DB_URL", matches = ".+")
class CustomerSearchPostgresIT {

    @DynamicPropertySource
    static void db(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> System.getenv("NGF_IT_DB_URL"));
        r.add("spring.datasource.username", () -> System.getenv().getOrDefault("NGF_IT_DB_USER", "postgres"));
        r.add("spring.datasource.password", () -> System.getenv().getOrDefault("NGF_IT_DB_PASSWORD", ""));
        r.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    }

    @Autowired CustomerService service;
    @Autowired JdbcTemplate jdbc;

    private UUID shopA, shopB;
    private String tag;

    @BeforeEach
    void shops() {
        shopA = UUID.randomUUID();
        shopB = UUID.randomUUID();
        tag = Long.toString(System.nanoTime(), 36).toUpperCase();
        // Live schema: tickets.customer_id holds the customer_users id (older dev DBs still point it at
        // the legacy customers table). Drop that FK inside this rolled-back test transaction only.
        jdbc.execute("ALTER TABLE tickets DROP CONSTRAINT IF EXISTS tickets_customer_id_fkey");
        jdbc.update("INSERT INTO shops (id, name, slug) VALUES (?, 'Shop A', ?), (?, 'Shop B', ?)", shopA, "a-" + shopA, shopB, "b-" + shopB);
    }

    /** A customer_users row with a unique 10-digit mobile. */
    private UUID person(String name, String mobile) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO customer_users (id, full_name, mobile, alternate_mobile, is_active) VALUES (?, ?, ?, '9000000001', true)", id, name, mobile);
        return id;
    }

    private void customerAppLogin(UUID customerUserId) {
        jdbc.update("INSERT INTO auth_device_sessions (principal_type, principal_id, app_type, device_id_hash, otp_verified_at, otp_expires_at)"
                + " VALUES ('CUSTOMER', ?, 'CUSTOMER', 'h', now(), now() + interval '1 day')", customerUserId);
    }

    private void partnerLogin(UUID id) {
        jdbc.update("INSERT INTO auth_device_sessions (principal_type, principal_id, app_type, device_id_hash, otp_verified_at, otp_expires_at)"
                + " VALUES ('SHOP_OWNER', ?, 'PARTNER', 'h', now(), now() + interval '1 day')", id);
    }

    private void bookedAt(UUID shop, UUID customerUserId) {
        jdbc.update("INSERT INTO tickets (id, shop_id, customer_id, tracking_id, status, created_at, updated_at) VALUES (?, ?, ?, ?, 'CREATED', now(), now())",
                UUID.randomUUID(), shop, customerUserId, "IT-" + tag + "-" + UUID.randomUUID().toString().substring(0, 6));
    }

    private String mobile(int n) { return "7" + String.format("%09d", Math.abs((tag + n).hashCode()) % 1_000_000_000); }

    @Test
    void searchIsShopScopedAndAppUserNeedsACustomerAppLogin() {
        String mApp = mobile(1), mOff = mobile(2), mOther = mobile(3), mOtherApp = mobile(4), mOwner = mobile(5);
        UUID appCust = person("Zed " + tag + " App", mApp);          // shop A + Customer App login
        UUID offCust = person("Zed " + tag + " Offline", mOff);      // shop A, never logged in
        UUID otherOff = person("Zed " + tag + " OtherShop", mOther); // shop B only, offline
        UUID otherApp = person("Zed " + tag + " OtherApp", mOtherApp); // shop B + Customer App login
        UUID owner = person("Zed " + tag + " Owner", mOwner);        // partner login only, not a customer
        bookedAt(shopA, appCust);
        bookedAt(shopA, offCust);
        bookedAt(shopB, otherOff);
        bookedAt(shopB, otherApp);
        customerAppLogin(appCust);
        customerAppLogin(otherApp);
        partnerLogin(owner);
        // A failed / incomplete login leaves no CUSTOMER session → offCust stays "Existing Customer".

        List<CustomerResponse> byName = service.search(shopA, "zed " + tag.toLowerCase());
        assertEquals(2, byName.size(), "name search = shop A's customers only");
        CustomerResponse a = byName.stream().filter(c -> c.getId().equals(appCust)).findFirst().orElseThrow();
        CustomerResponse o = byName.stream().filter(c -> c.getId().equals(offCust)).findFirst().orElseThrow();
        assertEquals("shop", a.getSource());
        assertTrue(a.getAppUser(), "logged into the Customer App");
        assertFalse(o.getAppUser(), "never logged in → not an App User");
        assertEquals("9000000001", o.getAlternatePhone(), "own customer → full details");

        // Other shop's customers: hidden by name; offline hidden by exact mobile; App User found by exact mobile only.
        assertTrue(service.search(shopA, "OtherShop").isEmpty());
        assertTrue(service.search(shopA, "OtherApp").isEmpty(), "outside App User not found by name");
        assertEquals(Optional.empty(), service.lookupByMobile(shopA, mOther), "other shop's offline customer hidden");
        CustomerResponse outsideApp = service.lookupByMobile(shopA, mOtherApp).orElseThrow();
        assertEquals("platform", outsideApp.getSource());
        assertTrue(outsideApp.getAppUser());
        assertNull(outsideApp.getAlternatePhone(), "no private details of an outside customer");
        assertNull(outsideApp.getAddress());
        assertEquals(1, service.search(shopA, mOtherApp).size(), "complete mobile → outside App User");
        List<CustomerResponse> partial = service.search(shopA, mOtherApp.substring(0, 6));
        assertTrue(partial.stream().noneMatch(c -> c.getId().equals(otherApp)),
                () -> "partial mobile never reaches outside the shop: " + partial.stream().map(c -> c.getName() + "/" + c.getMobile() + "/" + c.getSource()).toList());

        // Partner-only owner: not a customer here, not an App User.
        assertEquals(Optional.empty(), service.lookupByMobile(shopA, mOwner));
        assertTrue(service.search(shopA, "Owner").isEmpty());

        // Incomplete mobile → no lookup at all.
        assertEquals(Optional.empty(), service.lookupByMobile(shopA, mOtherApp.substring(0, 9)));
    }

    @Test
    void linkingAnAppUserIsRecordedOnceAndUpgradesToShopCustomer() {
        String m = mobile(7);
        UUID app = person("Link " + tag, m);
        customerAppLogin(app);
        assertEquals("platform", service.lookupByMobile(shopA, m).orElseThrow().getSource());

        service.linkPlatformUser(shopA, app);
        service.linkPlatformUser(shopA, app); // repeated link → still one row
        Integer rows = jdbc.queryForObject("SELECT COUNT(*) FROM customers WHERE shop_id = ? AND platform_user_id = ?", Integer.class, shopA, app);
        assertEquals(1, rows);
        CustomerResponse now = service.lookupByMobile(shopA, m).orElseThrow();
        assertEquals("shop", now.getSource());
        assertTrue(now.getAppUser());
        assertEquals(1, service.search(shopA, "Link " + tag).size(), "now in shop A's name search");
        assertTrue(service.search(shopB, "Link " + tag).isEmpty(), "still hidden from shop B");

        // Another shop's offline customer can't be linked by id.
        UUID off = person("Off " + tag, mobile(8));
        bookedAt(shopB, off);
        assertThrows(IllegalArgumentException.class, () -> service.linkPlatformUser(shopA, off));
    }
}
