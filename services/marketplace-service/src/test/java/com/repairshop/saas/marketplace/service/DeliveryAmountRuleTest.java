package com.repairshop.saas.marketplace.service;

import com.repairshop.saas.marketplace.entity.MarketplaceOrder;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Delivery / handover amount rule: the exact total is collected once; an order already paid is not collected again. */
class DeliveryAmountRuleTest {

    private static MarketplaceOrder order(String paymentStatus) {
        return MarketplaceOrder.builder().totalAmount(new BigDecimal("25000")).paymentStatus(paymentStatus).build();
    }

    @Test
    void pendingOrderNeedsTheExactTotal() {
        MarketplaceOrder o = order("PENDING");
        assertThrows(ResponseStatusException.class, () -> FixedPriceOrderService.requireAmount(o, Map.of()));
        assertThrows(ResponseStatusException.class, () -> FixedPriceOrderService.requireAmount(o, Map.of("amountCollected", "24999")));
        assertDoesNotThrow(() -> FixedPriceOrderService.requireAmount(o, Map.of("amountCollected", "25000.00")));
    }

    @Test
    void alreadyPaidOrderIsNotCollectedAgain() {
        assertDoesNotThrow(() -> FixedPriceOrderService.requireAmount(order("PAID"), Map.of()));
    }
}
