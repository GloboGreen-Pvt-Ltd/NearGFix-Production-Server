package com.repairshop.saas.order.controller;

import com.repairshop.saas.order.dto.SellOrderDtos.ConditionRow;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** A condition row without groupCode must be a 400 (IllegalArgumentException), not a DB not-null 500. */
class SellOrderConditionValidationTest {

    @Test
    void acceptsValidOrMissingConditions() {
        assertDoesNotThrow(() -> SellOrderController.validateConditions(null));
        assertDoesNotThrow(() -> SellOrderController.validateConditions(List.of(ConditionRow.builder().groupCode("SCREEN").build())));
    }

    @Test
    void rejectsMissingBlankOrLongGroupCode() {
        for (ConditionRow bad : Arrays.asList(null, ConditionRow.builder().build(), ConditionRow.builder().groupCode("  ").build())) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> SellOrderController.validateConditions(Arrays.asList(bad)));
            assertEquals("Each condition needs a groupCode", e.getMessage());
        }
        assertThrows(IllegalArgumentException.class,
                () -> SellOrderController.validateConditions(List.of(ConditionRow.builder().groupCode("x".repeat(101)).build())));
    }
}
