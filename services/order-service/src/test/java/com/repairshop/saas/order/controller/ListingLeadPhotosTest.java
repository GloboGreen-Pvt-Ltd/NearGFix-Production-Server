package com.repairshop.saas.order.controller;

import com.repairshop.saas.order.entity.SellOrder;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Lead device photos / details on GET /sell-orders/listing-quotations/{listingId}. */
class ListingLeadPhotosTest {

    private static SellOrder order(String front, String back, String side, String camera, String other) {
        SellOrder so = new SellOrder();
        so.setFrontImageUrl(front);
        so.setBackImageUrl(back);
        so.setSideImageUrl(side);
        so.setCameraImageUrl(camera);
        so.setOtherImageUrl(other);
        return so;
    }

    @Test
    void returnsEveryUploadedPhotoInOrderWithoutBlanksOrDuplicates() {
        SellOrder so = order("f.jpg", "b.jpg", " ", "f.jpg", "o.jpg");
        assertEquals(List.of("f.jpg", "b.jpg", "o.jpg"), ListingQuotationController.photosFor(so));
    }

    @Test
    void noSellOrderMeansEmptyListNeverNull() {
        assertEquals(List.of(), ListingQuotationController.photosFor(null));
    }

    @Test
    void openRequestIsVisibleToAnyShop() {
        assertTrue(ListingQuotationController.leadVisible("AVAILABLE", false));
        assertTrue(ListingQuotationController.leadVisible(null, false)); // older rows without a status
    }

    @Test
    void cancelledOrSoldRequestIsHiddenFromUnrelatedShops() {
        for (String st : List.of("CANCELLED", "CLOSED", "SOLD", "RESERVED")) {
            assertFalse(ListingQuotationController.leadVisible(st, false), st);
        }
    }

    @Test
    void cancelledOrSoldRequestStaysVisibleToTheQuotingOrBuyingShop() {
        for (String st : List.of("CANCELLED", "CLOSED", "SOLD")) {
            assertTrue(ListingQuotationController.leadVisible(st, true), st);
        }
    }
}
