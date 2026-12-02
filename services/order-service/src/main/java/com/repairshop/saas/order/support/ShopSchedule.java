package com.repairshop.saas.order.support;

import org.springframework.jdbc.core.JdbcTemplate;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Pickup / shop-visit slots from the shop's own data: working days (MON_FRI | MON_SAT | MON_SUN), pickup or
 * opening hours ("08:00 AM" / "20:30") and per-slot capacity (shop_pickup_slots, when present). One-hour slots;
 * today's ongoing slot stays bookable while at least {@link #MIN_LEFT_MIN} minutes remain, and its appointment
 * then starts "now" (rounded up to 5 minutes) — never before the current time. A shop with no hours falls back
 * to 08:00–21:00 every day; no slot rows means no capacity limit.
 */
public final class ShopSchedule {
    private ShopSchedule() {}

    static final LocalTime DEFAULT_OPEN = LocalTime.of(8, 0);
    static final LocalTime DEFAULT_CLOSE = LocalTime.of(21, 0);
    /** The ongoing slot is offered only while this many minutes are left in it. */
    public static final int MIN_LEFT_MIN = 15;
    private static final DateTimeFormatter SHOW = DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH);

    /** "08:00 AM", "8:00 pm", "08:00", "20:30" → time; anything else → null. */
    public static LocalTime parse(String s) {
        if (s == null || s.isBlank()) return null;
        String t = s.trim().toUpperCase(Locale.ENGLISH).replaceAll("\\s+", " ");
        try {
            if (t.endsWith("AM") || t.endsWith("PM")) {
                String[] hm = t.substring(0, t.length() - 2).trim().split(":");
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

    /** "Closed on Sundays…" for a non-working day, else null. */
    static String closedDay(String workingDays, LocalDate date) {
        DayOfWeek d = date.getDayOfWeek();
        String wd = workingDays == null ? "" : workingDays.trim().toUpperCase(Locale.ENGLISH);
        boolean closed = ("MON_FRI".equals(wd) && (d == DayOfWeek.SATURDAY || d == DayOfWeek.SUNDAY))
                || ("MON_SAT".equals(wd) && d == DayOfWeek.SUNDAY);
        return closed ? "The shop is closed on " + d.getDisplayName(TextStyle.FULL, Locale.ENGLISH) + "s — pick another day" : null;
    }

    /** One-hour slots inside [open, close): open..open+1h, …; the last one may be shorter (min 30 min). */
    public static List<LocalTime[]> hourSlots(LocalTime open, LocalTime close) {
        List<LocalTime[]> out = new ArrayList<>();
        for (LocalTime s = open; s.isBefore(close) && !s.plusMinutes(30).isAfter(close); ) {
            LocalTime e = s.plusHours(1).isAfter(close) || s.plusHours(1).isBefore(s) ? close : s.plusHours(1);
            out.add(new LocalTime[] {s, e});
            if (!e.isAfter(s) || e.equals(close)) break;
            s = e;
        }
        return out;
    }

    /** Why a slot can't be booked right now (past / ending), else null. Today's ongoing slot is fine while time is left. */
    public static String timeReason(LocalDate date, LocalTime start, LocalTime end, LocalDate today, LocalTime now) {
        if (date.isBefore(today)) return "Past";
        // Minutes (not LocalTime math) so a late-evening "now + 15 min" can't wrap past midnight.
        if (date.isEqual(today) && now.toSecondOfDay() / 60 + MIN_LEFT_MIN > end.toSecondOfDay() / 60) return "Past";
        return null;
    }

    /** The appointment time for a slot: its start, or — for today's ongoing slot — now rounded up to 5 minutes. */
    public static LocalTime effectiveStart(LocalDate date, LocalTime start, LocalDate today, LocalTime now) {
        if (!date.isEqual(today) || !now.isAfter(start)) return start;
        int m = now.getHour() * 60 + now.getMinute() + (now.getSecond() > 0 || now.getNano() > 0 ? 1 : 0);
        m = ((m + 4) / 5) * 5;
        return m >= 24 * 60 ? LocalTime.of(23, 55) : LocalTime.of(m / 60, m % 60);
    }

    private static Map<String, Object> shopRow(JdbcTemplate jdbc, UUID shopId) {
        if (shopId == null) return Map.of();
        // SELECT * — the hours columns differ between environments; missing ones read as null.
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM shops WHERE id = ?", shopId);
        return rows.isEmpty() ? Map.of() : rows.get(0);
    }

    /** Capacity / hours check for the slot [start, end) (start = the slot's own start); throws with the reason. */
    public static void validate(JdbcTemplate jdbc, UUID shopId, UUID orderId, LocalDate date, LocalTime start, LocalTime end) {
        validate(jdbc, shopId, orderId, date, start, end, "sell_orders");
    }

    /** As above; {@code bookingsTable} (a constant: sell_orders | repair_bookings) holds the bookings that use up capacity. */
    static void validate(JdbcTemplate jdbc, UUID shopId, UUID orderId, LocalDate date, LocalTime start, LocalTime end, String bookingsTable) {
        if (shopId == null) return;
        Map<String, Object> r = shopRow(jdbc, shopId);
        String closed = closedDay(str(r.get("working_days")), date);
        if (closed != null) throw new IllegalArgumentException(closed);
        LocalTime[] w = window(r);
        if (!end.isAfter(start)) throw new IllegalArgumentException("The slot must end after it starts");
        if (start.isBefore(w[0]) || end.isAfter(w[1])) {
            throw new IllegalArgumentException("Pick a slot between " + SHOW.format(w[0]) + " and " + SHOW.format(w[1]));
        }
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT to_regclass('public.shop_pickup_slots') IS NOT NULL", Boolean.class))) return;
        int dow = date.getDayOfWeek().getValue() % 7; // 0 = Sunday, as in shop_pickup_slots
        List<Map<String, Object>> slots = jdbc.queryForList(
                "SELECT capacity FROM shop_pickup_slots WHERE shop_id = ? AND (day_of_week IS NULL OR day_of_week = ?) "
                        + "AND start_time <= ? AND end_time > ? ORDER BY day_of_week NULLS LAST LIMIT 1",
                shopId, dow, java.sql.Time.valueOf(start), java.sql.Time.valueOf(start));
        if (slots.isEmpty()) return;
        Object cap = slots.get(0).get("capacity");
        int capacity = cap instanceof Number n ? n.intValue() : 10;
        // Bookings whose (effective) start falls inside this slot.
        Integer taken = jdbc.queryForObject(
                "SELECT count(*) FROM " + bookingsTable + " WHERE shop_id = ? AND pickup_date = ? AND pickup_slot_start >= ? AND pickup_slot_start < ? "
                        + "AND id <> ? AND status NOT IN ('CANCELLED', 'COMPLETED')",
                Integer.class, shopId, java.sql.Date.valueOf(date), java.sql.Time.valueOf(start), java.sql.Time.valueOf(end),
                orderId != null ? orderId : NIL); // "id <> NULL" would match nothing
        if (taken != null && taken >= capacity) throw new IllegalArgumentException("That slot is full — pick another time");
    }

    /** A day's slots: {start, end, effectiveStart, available, reason}; past / full / closed ones are unavailable. */
    public static List<Map<String, Object>> slots(JdbcTemplate jdbc, UUID shopId, UUID orderId, LocalDate date, LocalDate today, LocalTime now) {
        LocalTime[] w = window(shopRow(jdbc, shopId));
        List<Map<String, Object>> out = new ArrayList<>();
        for (LocalTime[] sl : hourSlots(w[0], w[1])) {
            String reason = timeReason(date, sl[0], sl[1], today, now);
            if (reason == null) {
                try { validate(jdbc, shopId, orderId, date, sl[0], sl[1]); } catch (IllegalArgumentException ex) { reason = ex.getMessage(); }
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("start", sl[0].toString());
            m.put("end", sl[1].toString());
            m.put("effectiveStart", effectiveStart(date, sl[0], today, now).toString());
            m.put("available", reason == null);
            m.put("reason", reason);
            out.add(m);
        }
        return out;
    }

    // ── Repair doorstep pickup ──────────────────────────────────────────────────
    // Same hours / working days / per-slot capacity as above, counted against repair_bookings. Unlike a shop
    // visit, a pickup slot that has already started is never offered: it must start at least PICKUP_LEAD_MIN
    // minutes from now (Asia/Kolkata).

    /** A pickup slot must start at least this many minutes from now. */
    public static final int PICKUP_LEAD_MIN = 15;
    /** How many days ahead a pickup may be booked. */
    public static final int PICKUP_MAX_DAYS = 30;
    private static final UUID NIL = new UUID(0L, 0L);

    /** "Past" / "Too far ahead" for a pickup slot, else null. */
    public static String pickupTimeReason(LocalDate date, LocalTime start, LocalDate today, LocalTime now) {
        if (date.isBefore(today)) return "Past";
        if (date.isAfter(today.plusDays(PICKUP_MAX_DAYS))) return "Too far ahead";
        if (date.isEqual(today) && start.toSecondOfDay() / 60 < now.toSecondOfDay() / 60 + PICKUP_LEAD_MIN) return "Past";
        return null;
    }

    private static boolean pickupOff(Map<String, Object> shop) {
        return shop.isEmpty() || Boolean.FALSE.equals(shop.get("pickup_enabled"));
    }

    /** Throws (→ 400) unless the shop takes pickups and [start, end) on date is still bookable. */
    public static void validatePickup(JdbcTemplate jdbc, UUID shopId, UUID bookingId, LocalDate date, LocalTime start, LocalTime end,
                                      LocalDate today, LocalTime now) {
        if (shopId == null) throw new IllegalArgumentException("Choose a shop for the pickup");
        if (date == null || start == null || end == null) throw new IllegalArgumentException("Choose a pickup date and time slot");
        if (pickupOff(shopRow(jdbc, shopId))) throw new IllegalArgumentException("This shop has paused doorstep pickup — choose another shop");
        String t = pickupTimeReason(date, start, today, now);
        if ("Past".equals(t)) throw new IllegalArgumentException("That pickup slot has already passed — pick a later time");
        if (t != null) throw new IllegalArgumentException("Pick a pickup date within the next " + PICKUP_MAX_DAYS + " days");
        validate(jdbc, shopId, bookingId, date, start, end, "repair_bookings");
    }

    /**
     * Pickup availability for {@code days} days from {@code from}, in a fixed number of queries:
     * {pickupEnabled, today, days: [{date, closed, reason, slots: [{start, end, available, reason}]}]}.
     * Past, closed-day, paused-shop and full slots come back with available=false and a reason.
     */
    public static Map<String, Object> pickupAvailability(JdbcTemplate jdbc, UUID shopId, UUID bookingId, LocalDate from, int days,
                                                         LocalDate today, LocalTime now) {
        Map<String, Object> r = shopRow(jdbc, shopId);
        boolean off = pickupOff(r);
        LocalTime[] w = window(r);
        List<LocalTime[]> base = hourSlots(w[0], w[1]);
        LocalDate to = from.plusDays(Math.max(1, days) - 1L);
        List<Map<String, Object>> caps = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT to_regclass('public.shop_pickup_slots') IS NOT NULL", Boolean.class))
                ? jdbc.queryForList("SELECT day_of_week, start_time, end_time, capacity FROM shop_pickup_slots WHERE shop_id = ?", shopId)
                : List.of();
        List<Map<String, Object>> booked = jdbc.queryForList(
                "SELECT pickup_date, pickup_slot_start FROM repair_bookings WHERE shop_id = ? AND pickup_date BETWEEN ? AND ? "
                        + "AND pickup_slot_start IS NOT NULL AND id <> ? AND status NOT IN ('CANCELLED', 'COMPLETED')",
                shopId, java.sql.Date.valueOf(from), java.sql.Date.valueOf(to), bookingId != null ? bookingId : NIL);

        List<Map<String, Object>> dayList = new ArrayList<>();
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            String closed = closedDay(str(r.get("working_days")), d);
            List<Map<String, Object>> slotList = new ArrayList<>();
            for (LocalTime[] sl : base) {
                String reason = off ? "Pickup paused" : closed != null ? "Closed" : pickupTimeReason(d, sl[0], today, now);
                if (reason == null) {
                    Integer cap = capacityFor(caps, d, sl[0]);
                    if (cap != null && countIn(booked, d, sl[0], sl[1]) >= cap) reason = "Full";
                }
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("start", sl[0].toString());
                m.put("end", sl[1].toString());
                m.put("available", reason == null);
                m.put("reason", reason);
                slotList.add(m);
            }
            Map<String, Object> day = new LinkedHashMap<>();
            day.put("date", d.toString());
            day.put("closed", closed != null);
            day.put("reason", closed);
            day.put("slots", slotList);
            dayList.add(day);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("pickupEnabled", !off);
        out.put("today", today.toString());
        out.put("leadMinutes", PICKUP_LEAD_MIN);
        out.put("days", dayList);
        return out;
    }

    /** The slot row covering start on date (a day-specific row wins over an every-day one), or null = no limit. */
    private static Integer capacityFor(List<Map<String, Object>> caps, LocalDate date, LocalTime start) {
        int iso = date.getDayOfWeek().getValue();          // 1 = Monday … 7 = Sunday
        Integer any = null;
        for (Map<String, Object> c : caps) {
            LocalTime a = toTime(c.get("start_time"));
            LocalTime b = toTime(c.get("end_time"));
            if (a == null || b == null || a.isAfter(start) || !b.isAfter(start)) continue;
            Object dw = c.get("day_of_week");
            int cap = c.get("capacity") instanceof Number n ? n.intValue() : 10;
            if (dw == null) { if (any == null) any = cap; continue; }
            int v = ((Number) dw).intValue();
            if (v == iso % 7 || v == iso) return cap;     // Sunday may be stored as 0 or 7
        }
        return any;
    }

    private static int countIn(List<Map<String, Object>> booked, LocalDate date, LocalTime start, LocalTime end) {
        int n = 0;
        for (Map<String, Object> b : booked) {
            Object pd = b.get("pickup_date");
            LocalDate d = pd instanceof java.sql.Date sd ? sd.toLocalDate() : pd instanceof LocalDate ld ? ld : null;
            LocalTime t = toTime(b.get("pickup_slot_start"));
            if (date.equals(d) && t != null && !t.isBefore(start) && t.isBefore(end)) n++;
        }
        return n;
    }

    private static LocalTime toTime(Object o) {
        if (o instanceof java.sql.Time t) return t.toLocalTime();
        if (o instanceof LocalTime t) return t;
        return o == null ? null : parse(String.valueOf(o));
    }

    private static String str(Object o) { return o == null ? null : String.valueOf(o); }
}
