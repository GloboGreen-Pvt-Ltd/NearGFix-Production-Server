package com.repairshop.saas.order.support;

import org.springframework.jdbc.core.JdbcTemplate;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Pickup / shop-visit slot rules from the shop's own data: working days (MON_FRI | MON_SAT | MON_SUN),
 * opening / closing time ("08:00 AM" or "20:30") and per-slot capacity (shop_pickup_slots). A shop with no
 * hours set falls back to 08:00–21:00 every day; no slot rows means no capacity limit.
 */
public final class ShopSchedule {
    private ShopSchedule() {}

    static final LocalTime DEFAULT_OPEN = LocalTime.of(8, 0);
    static final LocalTime DEFAULT_CLOSE = LocalTime.of(21, 0);
    private static final DateTimeFormatter SHOW = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH);

    /** "08:00 AM", "8:00 pm", "08:00", "20:30" → time; anything else → null. */
    public static LocalTime parse(String s) {
        if (s == null || s.isBlank()) return null;
        String t = s.trim().toUpperCase(Locale.ENGLISH).replaceAll("\s+", " ");
        try {
            if (t.endsWith("AM") || t.endsWith("PM")) {
                String core = t.substring(0, t.length() - 2).trim();
                String[] hm = core.split(":");
                int h = Integer.parseInt(hm[0]);
                int m = hm.length > 1 ? Integer.parseInt(hm[1]) : 0;
                if (h < 1 || h > 12 || m < 0 || m > 59) return null;
                return LocalTime.of(t.endsWith("PM") ? (h % 12) + 12 : h % 12, m);
            }
            String[] hm = t.split(":");
            return LocalTime.of(Integer.parseInt(hm[0]), hm.length > 1 ? Integer.parseInt(hm[1]) : 0);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The bookable window: the shop's pickup hours, else its opening hours, else the default. */
    static LocalTime[] window(Map<String, Object> shop) {
        LocalTime from = parse(str(shop.get("pickup_from_time")));
        LocalTime to = parse(str(shop.get("pickup_to_time")));
        if (from == null || to == null || !to.isAfter(from)) { from = parse(str(shop.get("opening_time"))); to = parse(str(shop.get("closing_time"))); }
        if (from == null || to == null || !to.isAfter(from)) { from = DEFAULT_OPEN; to = DEFAULT_CLOSE; }
        return new LocalTime[] {from, to};
    }

    /** Error message for a slot outside the shop's working days / hours, else null. */
    public static String check(String workingDays, String opening, String closing, LocalDate date, LocalTime start, LocalTime end) {
        DayOfWeek d = date.getDayOfWeek();
        String wd = workingDays == null ? "" : workingDays.trim().toUpperCase(Locale.ENGLISH);
        boolean closedDay = ("MON_FRI".equals(wd) && (d == DayOfWeek.SATURDAY || d == DayOfWeek.SUNDAY))
                || ("MON_SAT".equals(wd) && d == DayOfWeek.SUNDAY);
        if (closedDay) return "The shop is closed on " + d.getDisplayName(java.time.format.TextStyle.FULL, Locale.ENGLISH) + "s — pick another day";
        LocalTime open = parse(opening);
        LocalTime close = parse(closing);
        if (open == null || close == null || !close.isAfter(open)) { open = DEFAULT_OPEN; close = DEFAULT_CLOSE; }
        if (!end.isAfter(start)) return "The slot must end after it starts";
        if (start.isBefore(open) || end.isAfter(close)) return "Pick a slot between " + SHOW.format(open) + " and " + SHOW.format(close);
        return null;
    }

    /** Validates against the shop row and slot capacity; throws IllegalArgumentException with the reason. */
    public static void validate(JdbcTemplate jdbc, UUID shopId, UUID orderId, LocalDate date, LocalTime start, LocalTime end) {
        if (shopId == null) return;
        // SELECT * — the hours columns differ between environments; missing ones read as null.
        List<Map<String, Object>> shop = jdbc.queryForList("SELECT * FROM shops WHERE id = ?", shopId);
        Map<String, Object> r = shop.isEmpty() ? Map.of() : shop.get(0);
        LocalTime[] w = window(r);
        String err = check(str(r.get("working_days")), w[0].toString(), w[1].toString(), date, start, end);
        if (err != null) throw new IllegalArgumentException(err);
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT to_regclass('public.shop_pickup_slots') IS NOT NULL", Boolean.class))) return;
        int dow = date.getDayOfWeek().getValue() % 7; // 0 = Sunday, as in shop_pickup_slots
        List<Map<String, Object>> slots = jdbc.queryForList(
                "SELECT capacity FROM shop_pickup_slots WHERE shop_id = ? AND (day_of_week IS NULL OR day_of_week = ?) "
                        + "AND start_time <= ? AND end_time > ? ORDER BY day_of_week NULLS LAST LIMIT 1",
                shopId, dow, java.sql.Time.valueOf(start), java.sql.Time.valueOf(start));
        if (slots.isEmpty()) return;
        Object cap = slots.get(0).get("capacity");
        int capacity = cap instanceof Number n ? n.intValue() : 10;
        Integer taken = jdbc.queryForObject(
                "SELECT count(*) FROM sell_orders WHERE shop_id = ? AND pickup_date = ? AND pickup_slot_start = ? "
                        + "AND id <> ? AND status NOT IN ('CANCELLED', 'COMPLETED')",
                Integer.class, shopId, java.sql.Date.valueOf(date), java.sql.Time.valueOf(start), orderId);
        if (taken != null && taken >= capacity) throw new IllegalArgumentException("That slot is full — pick another time");
    }

    /** Slots for a day inside the shop's hours: {start, end, available, reason}; past / full / closed are unavailable. */
    public static List<Map<String, Object>> slots(JdbcTemplate jdbc, UUID shopId, UUID orderId, LocalDate date, LocalDate today, LocalTime now) {
        List<Map<String, Object>> shop = shopId == null ? List.of() : jdbc.queryForList("SELECT * FROM shops WHERE id = ?", shopId);
        LocalTime[] w = window(shop.isEmpty() ? Map.of() : shop.get(0));
        LocalTime open = w[0];
        LocalTime close = w[1];
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        // Same windows as the customer app: 2-hour slots from the start of the window (the last may be shorter).
        for (LocalTime s = open; !s.plusHours(1).isAfter(close); s = s.plusHours(2)) {
            LocalTime e = s.plusHours(2).isAfter(close) || s.plusHours(2).isBefore(s) ? close : s.plusHours(2);
            String reason = null;
            if (date.isBefore(today) || (date.isEqual(today) && s.isBefore(now))) reason = "Past";
            else {
                try { validate(jdbc, shopId, orderId, date, s, e); } catch (IllegalArgumentException ex) { reason = ex.getMessage(); }
            }
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("start", s.toString());
            m.put("end", e.toString());
            m.put("available", reason == null);
            m.put("reason", reason);
            out.add(m);
            if (!s.plusHours(2).isAfter(s)) break; // past midnight
        }
        return out;
    }

    private static String str(Object o) { return o == null ? null : String.valueOf(o); }
}
