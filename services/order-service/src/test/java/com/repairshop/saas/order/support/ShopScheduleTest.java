package com.repairshop.saas.order.support;

import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ShopScheduleTest {
    private static final LocalDate TODAY = LocalDate.of(2026, 12, 1);
    private static final LocalTime T = LocalTime.of(16, 10);

    @Test
    void oneHourSlotsInsideShopHours() {
        List<LocalTime[]> s = ShopSchedule.hourSlots(LocalTime.of(10, 0), LocalTime.of(20, 30));
        assertEquals(11, s.size());
        assertEquals(LocalTime.of(10, 0), s.get(0)[0]);
        assertEquals(LocalTime.of(11, 0), s.get(0)[1]);
        assertEquals(LocalTime.of(20, 30), s.get(10)[1]); // last one shorter, ends at closing
    }

    @Test
    void ongoingSlotIncludedExpiredHidden() {
        assertEquals("Past", ShopSchedule.timeReason(TODAY, LocalTime.of(15, 0), LocalTime.of(16, 0), TODAY, T));
        assertNull(ShopSchedule.timeReason(TODAY, LocalTime.of(16, 0), LocalTime.of(17, 0), TODAY, T)); // 4–5 PM at 4:10
        assertNull(ShopSchedule.timeReason(TODAY, LocalTime.of(17, 0), LocalTime.of(18, 0), TODAY, T));
        assertEquals("Past", ShopSchedule.timeReason(TODAY, LocalTime.of(16, 0), LocalTime.of(17, 0), TODAY, LocalTime.of(16, 50)));
        assertEquals("Past", ShopSchedule.timeReason(TODAY.minusDays(1), LocalTime.of(18, 0), LocalTime.of(19, 0), TODAY, T));
        assertEquals("Past", ShopSchedule.timeReason(TODAY, LocalTime.of(23, 0), LocalTime.of(23, 59), TODAY, LocalTime.of(23, 50)));
    }

    @Test
    void ongoingSlotStartsNowNeverEarlier() {
        assertEquals(LocalTime.of(16, 10), ShopSchedule.effectiveStart(TODAY, LocalTime.of(16, 0), TODAY, T));
        assertEquals(LocalTime.of(16, 15), ShopSchedule.effectiveStart(TODAY, LocalTime.of(16, 0), TODAY, LocalTime.of(16, 11, 5)));
        assertEquals(LocalTime.of(17, 0), ShopSchedule.effectiveStart(TODAY, LocalTime.of(17, 0), TODAY, T)); // future slot unchanged
        assertEquals(LocalTime.of(16, 0), ShopSchedule.effectiveStart(TODAY.plusDays(1), LocalTime.of(16, 0), TODAY, T));
    }

    @Test
    void shopHoursParsingAndClosedDays() {
        assertEquals(LocalTime.of(20, 30), ShopSchedule.parse("08:30 PM"));
        assertEquals(LocalTime.of(9, 0), ShopSchedule.parse("09:00"));
        assertNull(ShopSchedule.parse("later"));
        assertNotNull(ShopSchedule.closedDay("MON_SAT", LocalDate.of(2026, 12, 6))); // Sunday
        assertNull(ShopSchedule.closedDay("MON_SUN", LocalDate.of(2026, 12, 6)));
    }

    @Test
    void pickupSlotExpiresAtItsEndTime() {
        // pickupTimeReason takes the slot's END time.
        // 1:01 PM: 12–1 PM has ended; the ongoing 1–2 PM slot and every later one stay bookable.
        LocalTime t101 = LocalTime.of(13, 1);
        assertEquals("Past", ShopSchedule.pickupTimeReason(TODAY, LocalTime.of(13, 0), TODAY, t101));   // 12–1 PM
        assertNull(ShopSchedule.pickupTimeReason(TODAY, LocalTime.of(14, 0), TODAY, t101));             // 1–2 PM (ongoing)
        assertNull(ShopSchedule.pickupTimeReason(TODAY, LocalTime.of(15, 0), TODAY, t101));             // 2–3 PM
        assertNull(ShopSchedule.pickupTimeReason(TODAY, LocalTime.of(20, 0), TODAY, t101));             // 7–8 PM
        // 1:59 PM still offers 1–2 PM; at 2:00 PM sharp it has ended.
        assertNull(ShopSchedule.pickupTimeReason(TODAY, LocalTime.of(14, 0), TODAY, LocalTime.of(13, 59)));
        assertEquals("Past", ShopSchedule.pickupTimeReason(TODAY, LocalTime.of(14, 0), TODAY, LocalTime.of(14, 0)));
        // 8:39 PM: every slot of a 10 AM – 6 PM day is gone; tomorrow's 10–11 AM is open.
        assertEquals("Past", ShopSchedule.pickupTimeReason(TODAY, LocalTime.of(18, 0), TODAY, LocalTime.of(20, 39)));
        assertNull(ShopSchedule.pickupTimeReason(TODAY.plusDays(1), LocalTime.of(11, 0), TODAY, LocalTime.of(20, 39)));
        assertEquals("Past", ShopSchedule.pickupTimeReason(TODAY.minusDays(1), LocalTime.of(11, 0), TODAY, T));
        assertEquals("Too far ahead",
                ShopSchedule.pickupTimeReason(TODAY.plusDays(ShopSchedule.PICKUP_MAX_DAYS + 1), LocalTime.of(11, 0), TODAY, T));
    }
}
