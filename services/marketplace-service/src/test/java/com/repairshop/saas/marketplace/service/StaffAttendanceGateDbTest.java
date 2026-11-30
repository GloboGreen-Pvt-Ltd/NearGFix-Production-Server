package com.repairshop.saas.marketplace.service;

import com.repairshop.saas.common.notify.EmployeeAttendance;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.server.ResponseStatusException;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** Buy-order delivery assignment attendance gate on real PostgreSQL (attendance SQL is PG-only). Needs TEST_PG_URL. */
class StaffAttendanceGateDbTest {

    static JdbcTemplate jdbc;
    static final String TODAY = "(now() AT TIME ZONE 'Asia/Kolkata')::date";
    UUID shop, emp, tech;
    StaffAttendanceGate gate;

    @BeforeAll
    static void db() {
        String url = System.getenv("TEST_PG_URL");
        assumeTrue(url != null && !url.isBlank(), "TEST_PG_URL not set");
        jdbc = new JdbcTemplate(new DriverManagerDataSource(url, "postgres", System.getenv().getOrDefault("TEST_PG_PASSWORD", "test")));
    }

    @BeforeEach
    void fixtures() {
        gate = new StaffAttendanceGate(jdbc);
        shop = UUID.randomUUID(); emp = UUID.randomUUID(); tech = UUID.randomUUID();
        jdbc.update("INSERT INTO shops (id, name, slug) VALUES (?, 'T', ?)", shop, "m-" + shop);
        jdbc.update("INSERT INTO users (id, shop_id, email, role, is_active) VALUES (?,?,?,'TECHNICIAN',true)", emp, shop, emp + "@t.in");
        jdbc.update("INSERT INTO technicians (id, shop_id, name, user_id) VALUES (?,?,'E',?)", tech, shop, emp);
    }

    @Test
    void notCheckedInStaffIsRejected() {
        ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> gate.requireCheckedIn(shop, emp));
        assertEquals(409, e.getStatusCode().value());
        assertEquals(EmployeeAttendance.MESSAGE, e.getReason());
    }

    @Test
    void checkedInStaffIsAccepted() {
        jdbc.update("INSERT INTO technician_attendance (technician_id, attendance_date, check_in_time) VALUES (?, " + TODAY + ", '09:00')", tech);
        assertDoesNotThrow(() -> gate.requireCheckedIn(shop, emp));
    }

    @Test
    void userWithoutTechnicianRowIsRejected() {
        assertThrows(ResponseStatusException.class, () -> gate.requireCheckedIn(shop, UUID.randomUUID()));
    }

    @Test
    void ownerAsTechnicianNeedsNoAttendance() {
        jdbc.update("UPDATE technicians SET is_owner = true, owner_tech_enabled = true WHERE id = ?", tech);
        assertDoesNotThrow(() -> gate.requireCheckedIn(shop, emp));
        jdbc.update("UPDATE technicians SET owner_tech_enabled = false WHERE id = ?", tech); // exception only while ON
        assertThrows(ResponseStatusException.class, () -> gate.requireCheckedIn(shop, emp));
    }
}
