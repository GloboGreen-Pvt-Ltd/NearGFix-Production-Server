package com.repairshop.saas.marketplace.service;

import com.repairshop.saas.common.notify.EmployeeAttendance;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;

/**
 * Attendance gate for buy-order delivery assignment (always on, server-side).
 * Reuses {@link EmployeeAttendance}: same shop, active, checked in now; the
 * owner-as-technician row (is_owner + owner_tech_enabled) is exempt from attendance.
 */
@Component
@RequiredArgsConstructor
public class StaffAttendanceGate {

    private final JdbcTemplate jdbc;

    /** {@code staffUserId} is a users.id; its technician row(s) in {@code shopId} decide. 409 when none qualifies. */
    public void requireCheckedIn(UUID shopId, UUID staffUserId) {
        List<UUID> techs = jdbc.queryForList("SELECT id FROM technicians WHERE shop_id = ? AND user_id = ?", UUID.class, shopId, staffUserId);
        for (UUID t : techs) if (EmployeeAttendance.isAssignable(jdbc, shopId, t)) return;
        throw new ResponseStatusException(HttpStatus.CONFLICT, EmployeeAttendance.MESSAGE);
    }
}
