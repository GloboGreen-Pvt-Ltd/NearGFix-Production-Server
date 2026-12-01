package com.repairshop.saas.auth.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.util.UUID;

/** Customer-facing card for the "pickup shops near me" feed. */
@Data
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class PickupShopView {
    private UUID id;
    private String name;
    private String slug;
    private String mobile;
    private String address;         // human-readable joined address
    private String city;            // area / taluk for the short header
    private String district;
    private String state;
    private String pincode;
    private String gstNumber;       // exposed so the Deliver Invoice "FROM" block
                                    // can render the shop's GSTIN when present.
    private BigDecimal latitude;
    private BigDecimal longitude;
    private String frontImageUrl;
    private String bannerImageUrl;
    private String pickupFromTime;
    private String pickupToTime;
    private Integer pickupDistanceKm;
    /**
     * The shop's master pickup switch. The pickup-nearby feed already filters on
     * it, so it is always true there; it is exposed for /shops/{id}/public,
     * which serves any shop id and is where a client holding a stale card (deep
     * link, back-stack, cached list) can notice the shop stopped taking pickups.
     */
    private Boolean pickupEnabled;
    private Double distanceKm;      // computed from caller lat/lng
    // Shop opening hours (not the pickup window) for the customer app's
    // "Timings" / open-now: e.g. "09:30 AM", "09:00 PM", "MON_SAT", "Asia/Kolkata".
    private String openingTime;
    private String closingTime;
    private String workingDays;
    private String timezone;
}
