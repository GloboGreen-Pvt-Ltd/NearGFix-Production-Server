package com.repairshop.saas.marketplace.service;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Gate wiring without a database: technician lookup by user id, then the shared EmployeeAttendance rule. */
class StaffAttendanceGateTest {

    final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    final StaffAttendanceGate gate = new StaffAttendanceGate(jdbc);
    final UUID shop = UUID.randomUUID(), user = UUID.randomUUID(), tech = UUID.randomUUID();

    private void techRows(List<UUID> rows) {
        when(jdbc.queryForList(contains("FROM technicians WHERE shop_id = ? AND user_id = ?"), eq(UUID.class), eq(shop), eq(user))).thenReturn(rows);
    }

    @Test
    void rejectedWhenNotCheckedIn() {
        techRows(List.of(tech));
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(tech), eq(shop))).thenReturn(0);
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> gate.requireCheckedIn(shop, user)).getStatusCode().value());
    }

    @Test
    void acceptedWhenCheckedIn() {
        techRows(List.of(tech));
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq(tech), eq(shop))).thenReturn(1);
        assertDoesNotThrow(() -> gate.requireCheckedIn(shop, user));
    }

    @Test
    void rejectedWithoutTechnicianRow() {
        techRows(List.of());
        assertThrows(ResponseStatusException.class, () -> gate.requireCheckedIn(shop, user));
    }
}
