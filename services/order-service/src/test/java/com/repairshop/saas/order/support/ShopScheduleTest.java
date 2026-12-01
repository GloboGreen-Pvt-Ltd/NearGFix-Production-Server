package com.repairshop.saas.order.support;

import com.repairshop.saas.order.controller.SellOrderControllerStatusAccess;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

/** Pure rules: time parsing, closed days, hours window, customer completion status. */
class ShopScheduleTest {

    @Test
    void parsesShopTimeFormats() {
        assertEquals(LocalTime.of(8, 0), ShopSchedule.parse("08:00 AM"));
        assertEquals(LocalTime.of(19, 30), ShopSchedule.parse("7:30 pm"));
        assertEquals(LocalTime.of(0, 15), ShopSchedule.parse("12:15 AM"));
        assertEquals(LocalTime.of(20, 30), ShopSchedule.parse("20:30"));
        assertNull(ShopSchedule.parse("later"));
        assertNull(ShopSchedule.parse(null));
    }

    @Test
    void closedDaysAndHours() {
        LocalDate sat = LocalDate.of(2026, 12, 5);
        LocalDate sun = LocalDate.of(2026, 12, 6);
        assertNotNull(ShopSchedule.check("MON_FRI", "09:00", "18:00", sat, LocalTime.of(10, 0), LocalTime.of(11, 0)));
        assertNull(ShopSchedule.check("MON_SAT", "09:00", "18:00", sat, LocalTime.of(10, 0), LocalTime.of(11, 0)));
        assertNotNull(ShopSchedule.check("MON_SAT", "09:00", "18:00", sun, LocalTime.of(10, 0), LocalTime.of(11, 0)));
        assertNotNull(ShopSchedule.check("MON_SUN", "09:00", "18:00", sun, LocalTime.of(8, 0), LocalTime.of(9, 0)));
        assertNotNull(ShopSchedule.check(null, null, null, sun, LocalTime.of(20, 0), LocalTime.of(22, 0)));   // default 08:00–21:00
        assertNull(ShopSchedule.check(null, "bad", "bad", sun, LocalTime.of(10, 0), LocalTime.of(12, 0)));
        assertNotNull(ShopSchedule.check(null, null, null, sun, LocalTime.of(12, 0), LocalTime.of(11, 0)));    // end before start
    }

    @Test
    void customerCompletionIsDataBased() {
        assertEquals("COMPLETED", SellOrderControllerStatusAccess.status("PICKED_UP", null, Instant.now()));   // paid at the door, collected
        assertEquals("PICKED_UP", SellOrderControllerStatusAccess.status("PICKED_UP", null, null));            // historical, unpaid pickup
        assertEquals("COMPLETED", SellOrderControllerStatusAccess.status("PAID", Instant.now(), null));
        assertEquals("OUT_FOR_PICKUP", SellOrderControllerStatusAccess.status("OUT_FOR_PICKUP", null, Instant.now()));
    }
}
