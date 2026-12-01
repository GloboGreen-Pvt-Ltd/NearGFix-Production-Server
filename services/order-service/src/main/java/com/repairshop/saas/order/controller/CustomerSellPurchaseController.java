package com.repairshop.saas.order.controller;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.repairshop.saas.order.entity.SellOrder;
import com.repairshop.saas.order.exception.ConflictException;
import com.repairshop.saas.order.exception.ForbiddenException;
import com.repairshop.saas.order.exception.ResourceNotFoundException;
import com.repairshop.saas.order.repository.CustomerOrderRepository;
import com.repairshop.saas.order.repository.SellOrderRepository;
import com.repairshop.saas.order.support.ShopSchedule;
import com.repairshop.saas.common.notify.PartnerNotifications;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;

/**
 * The customer's side of a shop purchase (see {@link ShopPurchaseController}):
 * progress after a quote is accepted, approving or rejecting a revised price
 * (after the shop's inspection, or the final offer the owner approved after the
 * pickup person's doorstep inspection — status OUT_FOR_PICKUP, revision
 * SHOP_APPROVED), asking to negotiate it, the pickup PIN, and confirming (or
 * disputing) the shop's payout. Payment counts as done only when the customer
 * confirms it here.
 */
@RestController
@RequestMapping("/sell-orders")
@RequiredArgsConstructor
public class CustomerSellPurchaseController {

    private final JdbcTemplate jdbc;
    private final SellOrderRepository sellRepo;
    private final CustomerOrderRepository customerOrderRepo;
    private final PartnerNotifications partnerNotifications;
    private final ObjectMapper objectMapper;

    public record NoteRequest(String note) {}
    public record NegotiateRequest(String note, BigDecimal amount) {}

    @GetMapping("/{id}/purchase")
    public ResponseEntity<Map<String, Object>> view(HttpServletRequest req, @PathVariable UUID id) {
        owned(req, id);
        return ResponseEntity.ok(view(id));
    }

    @PostMapping("/{id}/revision/approve")
    @Transactional
    public ResponseEntity<Map<String, Object>> approveRevision(HttpServletRequest req, @PathVariable UUID id) {
        SellOrder s = lock(req, id);
        Map<String, Object> w = jdbc.queryForMap("SELECT * FROM sell_orders WHERE id = ?", id);
        if ("APPROVED".equals(w.get("revision_status")) && !"PRICE_REVISION_PENDING".equals(s.getStatus())) return ResponseEntity.ok(view(id));
        BigDecimal price = (BigDecimal) w.get("revised_price");
        if (doorstepOffer(s, w)) {
            // The final offer after the doorstep inspection: the pickup person pays this amount next.
            jdbc.update("UPDATE sell_orders SET final_price = revised_price, revision_status = 'APPROVED', updated_at = now() WHERE id = ?", id);
            customerOrderRepo.findByOrderNumber(s.getSellNumber()).ifPresent(co -> {
                co.setTotalAmount(price);
                customerOrderRepo.save(co);
            });
            notifyShop(s, "SELL_PICKUP_REVISION_AGREED", "Customer accepted the final price",
                    String.format("The customer accepted %s for %s. The pickup person can pay now.", ShopPurchaseController.rupees(price), s.getSellNumber()));
            return ResponseEntity.ok(view(id));
        }
        if (!"PRICE_REVISION_PENDING".equals(s.getStatus())) throw new ConflictException("There's no revised price waiting for you");
        jdbc.update("UPDATE sell_orders SET final_price = ?, revision_status = 'APPROVED', status = 'PRICE_CONFIRMED', updated_at = now() WHERE id = ?", price, id);
        customerOrderRepo.findByOrderNumber(s.getSellNumber()).ifPresent(co -> {
            co.setTotalAmount(price);
            customerOrderRepo.save(co);
        });
        notifyShop(s, "SELL_REVISION_APPROVED", "Revised price approved",
                String.format("The customer approved %s for %s. Record the payment next.", ShopPurchaseController.rupees(price), s.getSellNumber()));
        return ResponseEntity.ok(view(id));
    }

    @PostMapping("/{id}/revision/reject")
    @Transactional
    public ResponseEntity<Map<String, Object>> rejectRevision(HttpServletRequest req, @PathVariable UUID id, @RequestBody(required = false) NoteRequest body) {
        SellOrder s = lock(req, id);
        if ("REVISION_REJECTED".equals(s.getStatus())) return ResponseEntity.ok(view(id));
        Map<String, Object> w = jdbc.queryForMap("SELECT * FROM sell_orders WHERE id = ?", id);
        String note = trim(body == null ? null : body.note(), 500);
        if ("OUT_FOR_PICKUP".equals(s.getStatus()) && "REJECTED".equals(w.get("revision_status"))) return ResponseEntity.ok(view(id));
        if (doorstepOffer(s, w)) {
            jdbc.update("UPDATE sell_orders SET revision_status = 'REJECTED', revision_note = ?, updated_at = now() WHERE id = ?", note, id);
            notifyShop(s, "SELL_PICKUP_REVISION_DECLINED", "Customer declined the final price",
                    String.format("The customer declined %s for %s%s. Keep the quote, offer another price or cancel.",
                            ShopPurchaseController.rupees((BigDecimal) w.get("revised_price")), s.getSellNumber(), note == null ? "" : " (" + note + ")"));
            return ResponseEntity.ok(view(id));
        }
        if (!"PRICE_REVISION_PENDING".equals(s.getStatus())) throw new ConflictException("There's no revised price waiting for you");
        jdbc.update("UPDATE sell_orders SET revision_status = 'REJECTED', revision_note = ?, status = 'REVISION_REJECTED', updated_at = now() WHERE id = ?", note, id);
        notifyShop(s, "SELL_REVISION_REJECTED", "Revised price rejected",
                String.format("The customer rejected the revised price for %s%s. Keep the original quote, offer another price or cancel and return the device.",
                        s.getSellNumber(), note == null ? "" : " (" + note + ")"));
        return ResponseEntity.ok(view(id));
    }

    /** Asks the shop to reconsider a revised / final price (with an optional counter amount); the shop answers with a new price or the quote. */
    @PostMapping("/{id}/revision/negotiate")
    @Transactional
    public ResponseEntity<Map<String, Object>> negotiateRevision(HttpServletRequest req, @PathVariable UUID id, @RequestBody NegotiateRequest body) {
        SellOrder s = lock(req, id);
        Map<String, Object> w = jdbc.queryForMap("SELECT * FROM sell_orders WHERE id = ?", id);
        if ("NEGOTIATION".equals(w.get("revision_status"))) return ResponseEntity.ok(view(id));
        String note = trim(body == null ? null : body.note(), 500);
        BigDecimal ask = body == null ? null : body.amount();
        if (ask != null && (ask.signum() <= 0 || ask.compareTo(new BigDecimal("10000000")) > 0)) throw new IllegalArgumentException("Enter a valid amount");
        if (note == null && ask == null) throw new IllegalArgumentException("Tell the shop what price you expect");
        String text = ask == null ? note : "Asks " + ShopPurchaseController.rupees(ask) + (note == null ? "" : ": " + note);
        if (doorstepOffer(s, w)) {
            jdbc.update("UPDATE sell_orders SET revision_status = 'NEGOTIATION', revision_note = ?, updated_at = now() WHERE id = ?", text, id);
        } else if ("PRICE_REVISION_PENDING".equals(s.getStatus())) {
            jdbc.update("UPDATE sell_orders SET revision_status = 'NEGOTIATION', revision_note = ?, status = 'REVISION_REJECTED', updated_at = now() WHERE id = ?", text, id);
        } else {
            throw new ConflictException("There's no revised price waiting for you");
        }
        notifyShop(s, "SELL_REVISION_NEGOTIATION", "Customer wants to negotiate",
                String.format("The customer asked to negotiate the price for %s: %s", s.getSellNumber(), text));
        return ResponseEntity.ok(view(id));
    }

    @PostMapping("/{id}/payout/confirm")
    @Transactional
    public ResponseEntity<Map<String, Object>> confirmPayout(HttpServletRequest req, @PathVariable UUID id) {
        SellOrder s = lock(req, id);
        if ("PAID".equals(s.getStatus()) || "COMPLETED".equals(s.getStatus())) return ResponseEntity.ok(view(id));
        if (!"PAYMENT_PENDING".equals(s.getStatus())) throw new ConflictException("There's no payment to confirm yet");
        jdbc.update("UPDATE sell_orders SET payout_confirmed_at = now(), status = 'PAID', updated_at = now() WHERE id = ?", id);
        notifyShop(s, "SELL_PAYOUT_CONFIRMED", "Payment confirmed",
                String.format("The customer confirmed receiving %s for %s. You can complete the purchase.", ShopPurchaseController.rupees(s.getFinalPrice()), s.getSellNumber()));
        return ResponseEntity.ok(view(id));
    }

    @PostMapping("/{id}/payout/dispute")
    @Transactional
    public ResponseEntity<Map<String, Object>> disputePayout(HttpServletRequest req, @PathVariable UUID id, @RequestBody NoteRequest body) {
        SellOrder s = lock(req, id);
        if (!"PAYMENT_PENDING".equals(s.getStatus())) throw new ConflictException("There's no payment to dispute");
        String note = trim(body == null ? null : body.note(), 500);
        if (note == null) throw new IllegalArgumentException("Tell the shop what's wrong with the payment");
        jdbc.update("UPDATE sell_orders SET payout_dispute_note = ?, payout_recorded_at = NULL, status = 'PRICE_CONFIRMED', updated_at = now() WHERE id = ?", note, id);
        notifyShop(s, "SELL_PAYOUT_DISPUTED", "Payment not received",
                String.format("The customer hasn't received the payment for %s: %s", s.getSellNumber(), note));
        return ResponseEntity.ok(view(id));
    }

    public record ScheduleBody(String pickupDate, String slotStart, String slotEnd, String fulfilment, String addressId) {}

    private static final java.time.ZoneId IST = java.time.ZoneId.of("Asia/Kolkata");

    /** Bookable one-hour slots for a day (shop hours, closed days, capacity, server time) — the app offers only these. */
    @GetMapping("/{id}/schedule/slots")
    public ResponseEntity<List<Map<String, Object>>> scheduleSlots(HttpServletRequest req, @PathVariable UUID id, @RequestParam String date) {
        SellOrder s = owned(req, id);
        return ResponseEntity.ok(ShopSchedule.slots(jdbc, s.getShopId(), id, parseDate(date),
                java.time.LocalDate.now(IST), java.time.LocalTime.now(IST)));
    }

    /**
     * The customer's pickup / shop-visit time after acceptance; the method is the accepted quote's. Today's ongoing
     * slot is stored from "now" (rounded up to 5 min), so the shop's Assign Pickup / Shop Visit, the pickup person's
     * 10-minute reminder and the 5-minute accept window all use the real appointment time.
     */
    @PostMapping("/{id}/schedule")
    @Transactional
    public ResponseEntity<Map<String, Object>> schedule(HttpServletRequest req, @PathVariable UUID id, @RequestBody ScheduleBody body) {
        SellOrder s = lock(req, id);
        if (s.getShopId() == null) throw new ConflictException("Accept a quote first");
        if (!ShopPurchaseController.BEFORE_JOURNEY.contains(String.valueOf(s.getStatus()).toUpperCase(Locale.ROOT))) {
            throw new ConflictException("This order can't be rescheduled any more");
        }
        if (body == null) throw new IllegalArgumentException("Pick a date and time");
        java.time.LocalDate date = parseDate(body.pickupDate());
        java.time.LocalTime start;
        java.time.LocalTime end;
        try {
            start = java.time.LocalTime.parse(Objects.requireNonNull(body.slotStart()));
            end = body.slotEnd() == null || body.slotEnd().isBlank() ? start.plusHours(1) : java.time.LocalTime.parse(body.slotEnd());
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Pick a valid time slot");
        }
        java.time.LocalDate today = java.time.LocalDate.now(IST);
        java.time.LocalTime now = java.time.LocalTime.now(IST);
        if (date.isAfter(today.plusDays(60))) throw new IllegalArgumentException("Pick a date within the next 60 days");
        if (ShopSchedule.timeReason(date, start, end, today, now) != null) throw new IllegalArgumentException("That time has passed — pick another slot");
        ShopSchedule.validate(jdbc, s.getShopId(), id, date, start, end);
        String method = acceptedFulfilment(s);
        String want = body.fulfilment() == null ? "" : body.fulfilment().trim().toUpperCase(Locale.ROOT).replace("VISIT_SHOP", "SHOP_VISIT");
        if (!want.isEmpty() && !want.equals(method)) {
            throw new ConflictException("SHOP_VISIT".equals(method) ? "This shop buys at the shop — schedule a shop visit" : "This shop collects the device — schedule a pickup");
        }
        // Home Pickup needs the customer's own saved address (Change Address may switch to another one).
        UUID addressId = s.getAddressId();
        if ("PICKUP".equals(method) && body.addressId() != null && !body.addressId().isBlank()) {
            UUID picked;
            try { picked = UUID.fromString(body.addressId().trim()); } catch (IllegalArgumentException e) { throw new IllegalArgumentException("Pick a valid address"); }
            Integer mine = jdbc.queryForObject("SELECT count(*) FROM customer_addresses WHERE id = ? AND customer_user_id = ?",
                    Integer.class, picked, s.getCustomerUserId());
            if (mine == null || mine == 0) throw new IllegalArgumentException("Pick one of your saved addresses");
            addressId = picked;
        }
        if ("PICKUP".equals(method) && addressId == null) throw new IllegalArgumentException("Add a pickup address first");
        java.time.LocalTime at = ShopSchedule.effectiveStart(date, start, today, now);
        boolean moved = s.getPickupDate() != null;
        jdbc.update("UPDATE sell_orders SET pickup_date = ?, pickup_slot_start = ?, pickup_slot_end = ?, address_id = ?, "
                        + "status = CASE WHEN status = 'SELL_CONFIRMED' THEN 'PICKUP_SCHEDULED' ELSE status END, updated_at = now() WHERE id = ?",
                java.sql.Date.valueOf(date), java.sql.Time.valueOf(at), java.sql.Time.valueOf(end), addressId, id);
        boolean visit = "SHOP_VISIT".equals(method);
        String when = java.time.LocalDateTime.of(date, at).format(java.time.format.DateTimeFormatter.ofPattern("EEE, d MMM, h:mm a", Locale.ENGLISH));
        // Same approved group as the acceptance (Quote Accepted) — no new notification group.
        notifyShop(s, "SELL_CONFIRMED", visit ? (moved ? "Shop visit moved" : "Shop visit time chosen") : (moved ? "Pickup rescheduled" : "Pickup time chosen"),
                String.format("%s: the customer %s %s.", s.getSellNumber(), visit ? "will visit the shop on" : "chose pickup on", when));
        Map<String, Object> out = view(id);
        out.put("fulfilment", method);
        out.put("pickupDate", date.toString());
        out.put("pickupSlotStart", at.toString());
        out.put("pickupSlotEnd", end.toString());
        return ResponseEntity.ok(out);
    }

    /** The accepted quote's collection method, as the shop set it (same rule as the shop's purchase view). */
    private String acceptedFulfilment(SellOrder s) {
        List<String> notes = jdbc.queryForList("SELECT note FROM sell_order_quotations WHERE sell_order_id = ? AND shop_id = ? "
                + "ORDER BY updated_at DESC NULLS LAST LIMIT 1", String.class, s.getId(), s.getShopId());
        String note = notes.isEmpty() ? null : notes.get(0);
        return note != null && note.toLowerCase(Locale.ROOT).contains("visit the shop") ? "SHOP_VISIT" : "PICKUP";
    }

    private static java.time.LocalDate parseDate(String v) {
        try {
            return java.time.LocalDate.parse(Objects.requireNonNull(v));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Pick a valid date");
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private Map<String, Object> view(UUID id) {
        Map<String, Object> w = jdbc.queryForMap("SELECT * FROM sell_orders WHERE id = ?", id);
        String status = String.valueOf(w.get("status"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("status", SellOrderController.customerStatus(status, w.get("completed_at"), w.get("payout_recorded_at")));
        out.put("finalPrice", w.get("final_price"));
        Map<String, Object> pickup = new LinkedHashMap<>();
        pickup.put("personName", w.get("pickup_person_name"));
        pickup.put("personPhone", w.get("pickup_person_phone"));
        pickup.put("assignedAt", iso(w.get("pickup_assigned_at")));
        pickup.put("acceptedAt", iso(w.get("pickup_accepted_at")));
        pickup.put("startedAt", iso(w.get("pickup_started_at")));
        pickup.put("pickedUpAt", iso(w.get("picked_up_at")));
        pickup.put("receivedAt", iso(w.get("received_at")));
        pickup.put("otpVerifiedAt", iso(w.get("pickup_otp_verified_at")));
        // The pickup PIN: shown only here (never in a notification), until the pickup person verifies it at the door.
        pickup.put("pin", "OUT_FOR_PICKUP".equals(status) && w.get("pickup_otp_verified_at") == null ? w.get("pickup_otp") : null);
        out.put("pickup", pickup);
        Map<String, Object> inspection = null;
        if (w.get("inspection_json") != null) {
            try {
                Map<String, Object> full = objectMapper.readValue(w.get("inspection_json").toString(), new TypeReference<LinkedHashMap<String, Object>>() {});
                inspection = new LinkedHashMap<>();
                inspection.put("condition", full.get("condition"));
                inspection.put("modelVerified", full.get("modelVerified"));
                inspection.put("checks", full.get("checks"));
                inspection.put("photos", full.get("photos"));
                inspection.put("inspectedAt", iso(w.get("inspected_at")));
            } catch (Exception ignored) {
                // unreadable record: shown as not inspected
            }
        }
        out.put("inspection", inspection);
        if (w.get("revision_status") != null) {
            Map<String, Object> rev = new LinkedHashMap<>();
            rev.put("amount", w.get("revised_price"));
            rev.put("reason", w.get("revision_reason"));
            rev.put("status", w.get("revision_status"));
            rev.put("note", w.get("revision_note"));
            out.put("revision", rev);
        } else {
            out.put("revision", null);
        }
        Map<String, Object> payment = new LinkedHashMap<>();
        payment.put("method", w.get("payout_method"));
        payment.put("account", w.get("payout_account"));
        payment.put("reference", w.get("payout_reference"));
        payment.put("amount", w.get("payout_amount"));
        payment.put("recordedAt", iso(w.get("payout_recorded_at")));
        payment.put("paidAt", iso(w.get("payout_confirmed_at")));
        payment.put("status", w.get("payout_confirmed_at") != null ? "PAID" : w.get("payout_recorded_at") != null ? "AWAITING_CONFIRMATION" : "PENDING");
        out.put("payment", payment);
        out.put("completedAt", iso(w.get("completed_at")));
        out.put("cancelReason", w.get("cancel_reason"));
        out.put("cancelledBy", w.get("cancelled_by"));
        List<String> actions = new ArrayList<>();
        boolean doorstepOffer = "OUT_FOR_PICKUP".equals(status) && "SHOP_APPROVED".equals(w.get("revision_status")) && w.get("payout_recorded_at") == null;
        if ("PRICE_REVISION_PENDING".equals(status) || doorstepOffer) { actions.add("APPROVE_REVISION"); actions.add("REJECT_REVISION"); actions.add("NEGOTIATE_REVISION"); }
        if ("PAYMENT_PENDING".equals(status)) { actions.add("CONFIRM_PAYOUT"); actions.add("DISPUTE_PAYOUT"); }
        out.put("allowedActions", actions);
        return out;
    }

    /** The owner-approved final offer after the doorstep inspection, waiting for this customer's answer. */
    private static boolean doorstepOffer(SellOrder s, Map<String, Object> w) {
        return "OUT_FOR_PICKUP".equals(s.getStatus()) && "SHOP_APPROVED".equals(w.get("revision_status")) && w.get("payout_recorded_at") == null;
    }

    private SellOrder owned(HttpServletRequest req, UUID id) {
        Object u = req.getAttribute("userId");
        if (u == null) throw new ForbiddenException("Missing userId");
        SellOrder s = sellRepo.findById(id).orElseThrow(() -> new ResourceNotFoundException("Sell order not found"));
        if (!s.getCustomerUserId().equals(UUID.fromString(u.toString()))) throw new ForbiddenException("Not your sell order");
        return s;
    }

    private SellOrder lock(HttpServletRequest req, UUID id) {
        jdbc.queryForList("SELECT id FROM sell_orders WHERE id = ? FOR UPDATE", id);
        return owned(req, id);
    }

    private void notifyShop(SellOrder s, String key, String title, String body) {
        if (s.getShopId() == null) return;
        // Feed row + push for allowlisted kinds only (PartnerNotificationPolicy). Each call is
        // a distinct customer decision under the order's row lock, so no event key.
        partnerNotifications.notify(PartnerNotifications.Event.of(s.getShopId(), "purchase", key, title)
                .body(body).booking(s.getId(), s.getSellNumber()).kind("SELL_PURCHASE"));
    }

    private static String trim(String s, int max) {
        if (s == null || s.isBlank()) return null;
        String t = s.trim();
        return t.length() > max ? t.substring(0, max) : t;
    }

    private static String iso(Object o) {
        if (o == null) return null;
        if (o instanceof Timestamp t) return t.toInstant().toString();
        if (o instanceof OffsetDateTime odt) return odt.toInstant().toString();
        if (o instanceof Instant i) return i.toString();
        return o.toString();
    }
}
