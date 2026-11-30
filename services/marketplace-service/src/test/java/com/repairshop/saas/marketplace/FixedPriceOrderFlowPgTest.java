package com.repairshop.saas.marketplace;

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.util.UUID;

/**
 * The whole fixed-price flow (incl. handover OTP, pickup PIN and delivery OTP limits and their 20-thread
 * concurrency tests) on real PostgreSQL, so SELECT ... FOR UPDATE row locks and migrations 132/133 are exercised.
 * Needs TEST_PG_URL pointing at a database built from services/postgres/init (schema validated, not created).
 */
@EnabledIfEnvironmentVariable(named = "TEST_PG_URL", matches = ".+")
@SpringBootTest(properties = {
        "spring.datasource.driver-class-name=org.postgresql.Driver",
        "spring.jpa.hibernate.ddl-auto=validate",
        "spring.jpa.properties.hibernate.dialect=org.hibernate.dialect.PostgreSQLDialect",
        "spring.datasource.hikari.maximum-pool-size=25",
        "app.jwt.secret=" + FixedPriceOrderFlowTest.SECRET
})
@AutoConfigureMockMvc
class FixedPriceOrderFlowPgTest extends FixedPriceOrderFlowTest {

    @DynamicPropertySource
    static void pg(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> System.getenv("TEST_PG_URL"));
        r.add("spring.datasource.username", () -> System.getenv().getOrDefault("TEST_PG_USER", "postgres"));
        r.add("spring.datasource.password", () -> System.getenv().getOrDefault("TEST_PG_PASSWORD", "test"));
    }

    @Override
    protected void seedStaff() {
        UUID otherShop = UUID.randomUUID();
        for (UUID s : new UUID[] {shopA, otherShop})
            jdbc.update("INSERT INTO shops (id, name, slug) VALUES (?, 'T', ?) ON CONFLICT DO NOTHING", s, "fp-" + s);
        jdbc.update("INSERT INTO users (id, shop_id, email, role, is_active) VALUES (?,?,?,'TECHNICIAN',true) ON CONFLICT DO NOTHING",
                staffId, shopA, staffId + "@t.in");
        jdbc.update("INSERT INTO users (id, shop_id, email, role, is_active) VALUES (?,?,?,'TECHNICIAN',true) ON CONFLICT DO NOTHING",
                foreignStaff, otherShop, foreignStaff + "@t.in");
    }
}
