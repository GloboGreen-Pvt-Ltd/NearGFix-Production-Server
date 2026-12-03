package com.repairshop.saas.marketplace.service;

import org.junit.jupiter.api.Test;

import static com.repairshop.saas.marketplace.service.FixedPriceOrderService.HOME;
import static com.repairshop.saas.marketplace.service.FixedPriceOrderService.VISIT;
import static com.repairshop.saas.marketplace.service.FixedPriceOrderService.payMethod;
import static org.junit.jupiter.api.Assertions.*;

/** Customer Place Order: the chosen pay-on-delivery method (UPI / Card / Cash) is kept on the order. */
class BuyOrderPayMethodTest {

    @Test
    void homeDeliveryKeepsTheChosenMethod() {
        assertEquals("UPI", payMethod(HOME, "UPI"));
        assertEquals("CARD", payMethod(HOME, "card"));
        assertEquals("COD", payMethod(HOME, " COD "));
        assertEquals("COD", payMethod(HOME, null), "default for home delivery = cash on delivery");
        assertEquals("COD", payMethod(HOME, ""));
    }

    @Test
    void visitShopIsPayAtShopOnly() {
        assertEquals("PAY_AT_SHOP", payMethod(VISIT, null));
        assertEquals("PAY_AT_SHOP", payMethod(VISIT, "pay_at_shop"));
        assertNull(payMethod(VISIT, "UPI"));
        assertNull(payMethod(VISIT, "COD"));
    }

    @Test
    void unknownOrPrepaidMethodsAreRejected() {
        assertNull(payMethod(HOME, "ONLINE"));
        assertNull(payMethod(HOME, "PAY_AT_SHOP"));
        assertNull(payMethod(HOME, "RAZORPAY"));
    }
}
