package com.repairshop.saas.marketplace.service;

import com.repairshop.saas.marketplace.entity.MarketplaceProduct;
import com.repairshop.saas.marketplace.exception.BadRequestException;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** Manual "mark sold": partial within stock, full sell-out, and over-stock rejected (400) without changing stock. */
class SellRulesSaleTest {

    private static MarketplaceProduct listing(int qty, int sold) {
        MarketplaceProduct p = new MarketplaceProduct();
        p.setQuantity(qty);
        p.setSoldQuantity(sold);
        p.setStatus("ACTIVE");
        return p;
    }

    @Test
    void partialSaleWithinStock() {
        MarketplaceProduct p = listing(5, 2);
        assertFalse(SellRules.applySale(p, 2));
        assertEquals(4, p.getSoldQuantity());
        assertEquals("ACTIVE", p.getStatus());
    }

    @Test
    void exactOrNullSellsOut() {
        MarketplaceProduct a = listing(5, 2);
        assertTrue(SellRules.applySale(a, 3));
        assertEquals(5, a.getSoldQuantity());
        assertEquals("SOLD", a.getStatus());
        MarketplaceProduct b = listing(5, 2);
        assertTrue(SellRules.applySale(b, null));
        assertEquals(5, b.getSoldQuantity());
    }

    @Test
    void moreThanAvailableIsRejected() {
        MarketplaceProduct p = listing(5, 2);
        BadRequestException e = assertThrows(BadRequestException.class, () -> SellRules.applySale(p, 9));
        assertTrue(e.getMessage().startsWith("Only 3 in stock"));
        assertEquals(2, p.getSoldQuantity());
        assertEquals("ACTIVE", p.getStatus());
    }
}
