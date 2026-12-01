package com.repairshop.saas.marketplace.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** Additive, idempotent columns read/written with JDBC (not mapped on the entity, so ddl-auto=validate is unaffected). */
@Slf4j
@Configuration
@RequiredArgsConstructor
public class MarketplaceSchemaInitializer {
    private final JdbcTemplate jdbc;

    @Bean
    ApplicationRunner ensureMarketplaceOrderColumns() {
        return args -> {
            for (String col : new String[] {"visit_date DATE", "visit_slot VARCHAR(40)", "checkout_group VARCHAR(64)"}) {
                try { jdbc.execute("ALTER TABLE marketplace_orders ADD COLUMN IF NOT EXISTS " + col); }
                catch (Exception e) { log.warn("Could not ensure marketplace_orders.{}: {}", col, e.getMessage()); }
            }
        };
    }
}
