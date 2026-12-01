package com.repairshop.saas.order.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Recovery for listing / sell-order drift (a sync missed by an older app or server version, a listing
 * published after its order closed, duplicates from before the unique index). Runs every 10 minutes;
 * each statement is idempotent and only ever closes listings — it never re-publishes one.
 */
@Slf4j
@Configuration
@EnableScheduling
@RequiredArgsConstructor
public class ListingSyncReconciler {

    private final JdbcTemplate jdbc;

    @Scheduled(initialDelayString = "${app.listing-sync.initial-delay-ms:60000}", fixedDelayString = "${app.listing-sync.delay-ms:600000}")
    public void reconcile() {
        try {
            if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT to_regclass('public.marketplace_listings') IS NOT NULL", Boolean.class))) return;
            int[] n = reconcileOnce();
            if (n[0] + n[1] + n[2] > 0) log.info("Listing sync: {} cancelled, {} sold, {} duplicate(s) closed", n[0], n[1], n[2]);
        } catch (Exception e) {
            log.warn("Listing sync skipped: {}", e.getMessage());
        }
    }

    /** {cancelled, sold, duplicates closed} — public for tests. */
    public int[] reconcileOnce() {
        int cancelled = jdbc.update("UPDATE marketplace_listings l SET status = 'CANCELLED', updated_at = now() FROM sell_orders s "
                + "WHERE l.sell_order_id = s.id AND s.status = 'CANCELLED' AND l.status IN ('AVAILABLE', 'RESERVED')");
        int sold = jdbc.update("UPDATE marketplace_listings l SET status = 'SOLD', updated_at = now() FROM sell_orders s "
                + "WHERE l.sell_order_id = s.id AND (s.status = 'COMPLETED' OR s.completed_at IS NOT NULL OR s.picked_up_at IS NOT NULL) "
                + "AND l.status IN ('AVAILABLE', 'RESERVED')");
        int dup = jdbc.update("UPDATE marketplace_listings l SET status = 'CANCELLED', updated_at = now() WHERE l.sell_order_id IS NOT NULL "
                + "AND l.status IN ('AVAILABLE', 'RESERVED') AND EXISTS (SELECT 1 FROM marketplace_listings o WHERE o.sell_order_id = l.sell_order_id "
                + "AND o.status IN ('AVAILABLE', 'RESERVED') AND (o.created_at, o.id) < (l.created_at, l.id))");
        return new int[] {cancelled, sold, dup};
    }
}
