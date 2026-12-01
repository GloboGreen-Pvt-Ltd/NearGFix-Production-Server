package com.repairshop.saas.order.controller;

/** Test bridge to the package-private customer status rule. */
public final class SellOrderControllerStatusAccess {
    private SellOrderControllerStatusAccess() {}

    public static String status(String status, Object completedAt, Object payoutRecordedAt) {
        return SellOrderController.customerStatus(status, completedAt, payoutRecordedAt);
    }
}
