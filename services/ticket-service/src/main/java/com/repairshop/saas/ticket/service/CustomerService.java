package com.repairshop.saas.ticket.service;

import com.repairshop.saas.ticket.dto.CustomerRequest;
import com.repairshop.saas.ticket.dto.CustomerResponse;
import com.repairshop.saas.ticket.entity.PlatformCustomerAddress;
import com.repairshop.saas.ticket.entity.PlatformCustomerUser;
import com.repairshop.saas.ticket.repository.PlatformCustomerAddressRepository;
import com.repairshop.saas.ticket.repository.PlatformCustomerUserRepository;
import com.repairshop.saas.ticket.repository.TicketRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class CustomerService {

    private static final int MAX_LIST_SIZE = 200;
    private static final int MAX_PLATFORM_RESULTS = 50;

    private final PlatformCustomerUserRepository platformCustomerUserRepository;
    private final PlatformCustomerAddressRepository platformCustomerAddressRepository;
    private final TicketRepository ticketRepository;
    private final JdbcTemplate jdbc;

    // ── Shop isolation + App User rules ────────────────────────────────────────
    // A shop's customers: anyone with a ticket at the shop, or a row in the shop's
    // `customers` link table (by platform_user_id or the same mobile). Name / partial
    // searches only ever see these. Outside the shop, a person is visible only through an
    // exact, complete mobile lookup AND only when they are a verified Customer App user —
    // and then without address / alternate number / ID proof.
    private static final String SHOP_MEMBER_SQL =
            "(EXISTS (SELECT 1 FROM tickets t WHERE t.shop_id = ? AND (t.customer_id = cu.id OR t.customer_phone = cu.mobile))"
            + " OR EXISTS (SELECT 1 FROM customers c WHERE c.shop_id = ? AND (c.platform_user_id = cu.id OR c.phone = cu.mobile)))";
    // Production has no legacy `customers` link table: same shape and parameter count,
    // tickets only (the CAST(? AS uuid) IS NULL slot consumes the second shopId, always false).
    private static final String SHOP_MEMBER_SQL_TICKETS_ONLY =
            "(EXISTS (SELECT 1 FROM tickets t WHERE t.shop_id = ? AND (t.customer_id = cu.id OR t.customer_phone = cu.mobile))"
            + " OR CAST(? AS uuid) IS NULL)";

    /** SHOP_MEMBER_SQL when the `customers` link table exists, else the tickets-only form. */
    private String shopMemberSql() {
        return hasTable("customers") ? SHOP_MEMBER_SQL : SHOP_MEMBER_SQL_TICKETS_ONLY;
    }
    private static final String APP_USER_SQL =
            "EXISTS (SELECT 1 FROM auth_device_sessions s WHERE s.principal_id = cu.id"
            + " AND s.principal_type = 'CUSTOMER' AND s.app_type = 'CUSTOMER')";
    /** Global exact-mobile lookups per shop per minute (anti-enumeration). */
    private static final int GLOBAL_LOOKUPS_PER_MIN = 30;
    private final java.util.concurrent.ConcurrentHashMap<UUID, long[]> lookupWindow = new java.util.concurrent.ConcurrentHashMap<>();

    private boolean hasTable(String name) {
        try { return Boolean.TRUE.equals(jdbc.queryForObject("SELECT to_regclass(?) IS NOT NULL", Boolean.class, "public." + name)); }
        catch (RuntimeException e) { return false; }
    }

    /** Verified Customer App user (completed Customer App login at least once). */
    boolean isAppUser(UUID customerUserId) {
        if (customerUserId == null || !hasTable("auth_device_sessions")) return false;
        Boolean b = jdbc.queryForObject("SELECT " + APP_USER_SQL.replace("cu.id", "?"), Boolean.class, customerUserId);
        return Boolean.TRUE.equals(b);
    }

    /** Linked to this shop (ticket or shop link row). */
    boolean isShopCustomer(UUID shopId, PlatformCustomerUser u) {
        if (shopId == null || u == null) return false;
        Boolean b = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM customer_users cu WHERE cu.id = ? AND " + shopMemberSql() + ")",
                Boolean.class, u.getId(), shopId, shopId);
        return Boolean.TRUE.equals(b);
    }

    /** At most GLOBAL_LOOKUPS_PER_MIN global lookups per shop per minute. */
    private boolean allowGlobalLookup(UUID shopId) {
        long now = System.currentTimeMillis();
        long[] w = lookupWindow.computeIfAbsent(shopId, k -> new long[] {now, 0});
        synchronized (w) {
            if (now - w[0] > 60_000) { w[0] = now; w[1] = 0; }
            return ++w[1] <= GLOBAL_LOOKUPS_PER_MIN;
        }
    }

    /** Records the shop ↔ customer link once (the shop's `customers` row), safe under concurrent saves. */
    private void linkToShop(UUID shopId, PlatformCustomerUser u) {
        if (shopId == null || u == null || !hasTable("customers")) return;
        // Serialise links of the same (shop, customer) — two simultaneous saves create one row.
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtext(?))", (shopId + ":" + u.getId()));
        int updated = jdbc.update("UPDATE customers SET platform_user_id = ?, updated_at = now() WHERE shop_id = ? AND platform_user_id IS NULL AND phone = ?",
                u.getId(), shopId, u.getMobile());
        Boolean exists = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM customers WHERE shop_id = ? AND (platform_user_id = ? OR phone = ?))",
                Boolean.class, shopId, u.getId(), u.getMobile());
        if (updated == 0 && !Boolean.TRUE.equals(exists)) {
            String name = u.getFullName() == null || u.getFullName().isBlank() ? "Customer" : u.getFullName().trim();
            jdbc.update("INSERT INTO customers (id, shop_id, name, phone, platform_user_id, created_at, updated_at) VALUES (?, ?, ?, ?, ?, now(), now())",
                    UUID.randomUUID(), shopId, name, u.getMobile() == null ? "" : u.getMobile(), u.getId());
        }
    }

    /** Default dev OTP seeded on every shop-created customer_users row so the
     *  customer can log into the mobile app with mobile + 123456 without
     *  going through the full sign-up form. Auth-service overrides this when
     *  the customer triggers the real OTP flow. */
    private static final String DEFAULT_DEV_OTP = "123456";

    @Transactional
    public CustomerResponse create(UUID shopId, CustomerRequest request) {
        // Shop-side customer create now writes the platform tables directly:
        //   customer_users     ← name, mobile, email, dev OTP
        //   customer_addresses ← the raw address as the default home row
        // The legacy per-shop `customers` table is no longer inserted to.
        String name  = request.getName()    != null ? request.getName().trim()    : null;
        String email = request.getEmail()   != null && !request.getEmail().isBlank()
                ? request.getEmail().trim().toLowerCase() : null;
        String phone = normalizePhone(request.getPhone());
        String addr  = request.getAddress() != null ? request.getAddress().trim() : null;
        String idProofUrl = trimOrNull(request.getIdProofUrl());
        // Optional second number; ignored when it repeats the primary one.
        String altPhone = normalizePhone(request.getAlternatePhone());
        if (altPhone != null && altPhone.equals(phone)) altPhone = null;

        // If a customer_users row already exists for this mobile, reuse it
        // instead of failing on the UNIQUE constraint. Refresh the name/email
        // from the form so the shop can correct stale data.
        PlatformCustomerUser user = phone == null
                ? null
                : platformCustomerUserRepository.findByMobile(phone).orElse(null);
        if (user == null) {
            user = new PlatformCustomerUser();
            user.setFullName(name);
            user.setEmail(email);
            user.setMobile(phone);
            user.setIdProofUrl(idProofUrl);
            user.setAlternateMobile(altPhone);
            user.setIsActive(true);
            user.setOtpCode(DEFAULT_DEV_OTP);
        } else {
            if (name != null && !name.isBlank()) user.setFullName(name);
            if (email != null) user.setEmail(email);
            if (idProofUrl != null) user.setIdProofUrl(idProofUrl);
            if (altPhone != null) user.setAlternateMobile(altPhone);
            if (user.getOtpCode() == null) user.setOtpCode(DEFAULT_DEV_OTP);
            user.setIsActive(true);
        }
        user = platformCustomerUserRepository.save(user);
        // Saved from this shop's booking flow → this shop's customer from now on.
        platformCustomerUserRepository.flush();
        linkToShop(shopId, user);

        // Prefer the structured fields (addressLine / locality / city / state /
        // pincode) when the form provided them; fall back to the concatenated
        // `address` string otherwise. Only inserts a default "home" address
        // when one doesn't already exist for this customer.
        String addressLine = trimOrNull(request.getAddressLine());
        String locality    = trimOrNull(request.getLocality());
        String city        = trimOrNull(request.getCity());
        String state       = trimOrNull(request.getState());
        String pincode     = trimOrNull(request.getPincode());
        if (addressLine == null && addr != null && !addr.isBlank()) addressLine = addr;

        boolean anyAddressField = addressLine != null || locality != null
                || city != null || state != null || pincode != null;
        if (anyAddressField) {
            boolean hasDefault = platformCustomerAddressRepository
                    .findPreferred(user.getId())
                    .map(a -> Boolean.TRUE.equals(a.getIsDefault()))
                    .orElse(false);
            if (!hasDefault) {
                PlatformCustomerAddress a = new PlatformCustomerAddress();
                a.setCustomerUserId(user.getId());
                a.setAddressLine(addressLine);
                a.setLocality(locality);
                a.setCity(city);
                a.setState(state);
                a.setPincode(pincode);
                a.setIsDefault(true);
                platformCustomerAddressRepository.save(a);
            }
        }
        return toResponse(shopId, user, true);
    }

    private static String trimOrNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    @Transactional(readOnly = true)
    public List<CustomerResponse> search(UUID shopId, String q) {
        // Name / partial search: ONLY this shop's customers (no platform-wide name search,
        // no other shops' customers, no partner / employee accounts unless they are this shop's customers).
        String query = (q != null ? q.trim() : "");
        if (shopId == null) return List.of();
        String like = "%" + query.toLowerCase(java.util.Locale.ROOT).replace("%", "").replace("_", "\\_") + "%";
        String digits = query.replaceAll("\\D", "");
        List<UUID> ids = query.isEmpty()
                ? jdbc.queryForList("SELECT cu.id FROM customer_users cu WHERE (cu.is_active IS NULL OR cu.is_active) AND " + shopMemberSql()
                        + " ORDER BY cu.full_name NULLS LAST LIMIT " + MAX_LIST_SIZE, UUID.class, shopId, shopId)
                : jdbc.queryForList("SELECT cu.id FROM customer_users cu WHERE (cu.is_active IS NULL OR cu.is_active)"
                        + " AND (LOWER(COALESCE(cu.full_name, '')) LIKE ? OR (? <> '' AND cu.mobile LIKE ?)) AND " + shopMemberSql()
                        + " ORDER BY cu.full_name NULLS LAST LIMIT " + MAX_PLATFORM_RESULTS,
                        UUID.class, like, digits, "%" + digits + "%", shopId, shopId);
        List<CustomerResponse> out = new ArrayList<>(ids.size());
        for (PlatformCustomerUser u : platformCustomerUserRepository.findAllById(ids)) out.add(toResponse(shopId, u, true));
        out.sort(java.util.Comparator.comparing(c -> String.valueOf(c.getName()).toLowerCase(java.util.Locale.ROOT)));
        // A complete mobile number may also find a verified Customer App user from outside the shop.
        String exact = normalizePhone(digits);
        if (exact != null && exact.length() == 10 && out.stream().noneMatch(c -> exact.equals(lastTenDigits(c.getMobile())))) {
            lookupByMobile(shopId, exact).ifPresent(out::add);
        }
        return out;
    }

    /**
     * Lookup a customer by exact mobile number against customer_users only.
     * Used by the owner New-Customer form so an existing person isn't
     * double-created. Returns empty (→ 204) when no row matches.
     */
    @Transactional(readOnly = true)
    public Optional<CustomerResponse> lookupByMobile(UUID shopId, String mobile) {
        // Exact, complete 10-digit mobile only. This shop's customer → full details;
        // a verified Customer App user from outside the shop → name + mobile only;
        // anyone else (another shop's offline customer, partner / employee-only accounts) → not found.
        String phone = normalizePhone(mobile);
        if (phone == null || shopId == null) return Optional.empty();
        String ten = lastTenDigits(phone.replaceAll("\\D", ""));
        if (ten == null || ten.length() != 10) return Optional.empty();
        Optional<PlatformCustomerUser> found = platformCustomerUserRepository.findByMobile(ten)
                .or(() -> platformCustomerUserRepository.findByMobile(phone));
        if (found.isEmpty()) return Optional.empty();
        PlatformCustomerUser u = found.get();
        if (isShopCustomer(shopId, u)) return Optional.of(toResponse(shopId, u, true));
        if (!allowGlobalLookup(shopId)) return Optional.empty();
        return isAppUser(u.getId()) ? Optional.of(toResponse(shopId, u, false)) : Optional.empty();
    }

    /**
     * Returns the existing platform customer row for the given id.
     * The old per-shop "materialization" no longer happens — there's a
     * single customer_users row that every shop references.
     */
    @Transactional
    public CustomerResponse linkPlatformUser(UUID shopId, UUID platformUserId) {
        if (platformUserId == null) {
            throw new IllegalArgumentException("platformUserId is required");
        }
        PlatformCustomerUser u = platformCustomerUserRepository.findById(platformUserId)
                .orElseThrow(() -> new IllegalArgumentException(
                        "Platform customer not found: " + platformUserId));
        // Only this shop's own customer or a verified Customer App user can be linked here
        // (never another shop's offline customer picked by id).
        if (!isShopCustomer(shopId, u) && !isAppUser(u.getId())) {
            throw new IllegalArgumentException("Platform customer not found: " + platformUserId);
        }
        linkToShop(shopId, u);
        return toResponse(shopId, u, true);
    }

    private static String joinAddress(PlatformCustomerAddress a) {
        if (a == null) return null;
        String joined = java.util.stream.Stream.of(
                        a.getAddressLine(), a.getLocality(), a.getCity(), a.getState(), a.getPincode())
                .filter(s -> s != null && !s.isBlank())
                .reduce((x, y) -> x + ", " + y)
                .orElse(null);
        return joined;
    }

    private static String normalizePhone(String raw) {
        if (raw == null) return null;
        String s = raw.replaceAll("[\\s+\\-]", "");
        if (s.length() > 10 && s.startsWith("91")) s = s.substring(s.length() - 10);
        return s.isEmpty() ? null : s;
    }

    private static String lastTenDigits(String phone) {
        if (phone == null || phone.length() <= 10) return phone;
        return phone.substring(phone.length() - 10);
    }

    // The old toResponse(Customer) helper was removed along with the
    // per-shop customers table; everything now flows through
    // toPlatformResponse(PlatformCustomerUser) below.

    /** shopCustomer=true: full details (this shop's customer); false: name + mobile only (outside App User). */
    private CustomerResponse toResponse(UUID shopId, PlatformCustomerUser u, boolean shopCustomer) {
        boolean ownShop = shopCustomer && isShopCustomer(shopId, u);
        boolean app = isAppUser(u.getId());
        if (!ownShop) {
            return CustomerResponse.builder()
                    .id(u.getId()).name(u.getFullName()).phone(u.getMobile()).mobile(u.getMobile())
                    .bookingCount(0L).source("platform").platformUserId(u.getId()).appUser(app).build();
        }
        CustomerResponse r = toPlatformResponse(shopId, u);
        r.setSource("shop");
        r.setAppUser(app);
        return r;
    }

    private CustomerResponse toPlatformResponse(UUID shopId, PlatformCustomerUser u) {
        PlatformCustomerAddress addr = platformCustomerAddressRepository
                .findPreferred(u.getId()).orElse(null);
        long bookingCount = shopId == null ? 0L : ticketRepository.countByShopIdAndCustomerId(shopId, u.getId());
        Instant lastBookingAt = shopId == null ? null : ticketRepository
                .findFirstByShopIdAndCustomerIdOrderByCreatedAtDesc(shopId, u.getId())
                .map(t -> t.getCreatedAt())
                .orElse(null);
        CustomerResponse.CustomerResponseBuilder b = CustomerResponse.builder()
                .id(u.getId())
                .name(u.getFullName())
                .email(u.getEmail())
                .phone(u.getMobile())
                .mobile(u.getMobile())
                .alternatePhone(u.getAlternateMobile())
                .idProofUrl(u.getIdProofUrl())
                .address(joinAddress(addr))
                .createdAt(null)
                .bookingCount(bookingCount)
                .lastBookingAt(lastBookingAt)
                .source("platform")
                .platformUserId(u.getId());
        applyAddress(b, addr);
        return b.build();
    }

    private static void applyAddress(CustomerResponse.CustomerResponseBuilder b, PlatformCustomerAddress a) {
        if (a == null) return;
        b.addressLine(a.getAddressLine())
                .locality(a.getLocality())
                .city(a.getCity())
                .district(a.getDistrict())
                .taluk(a.getTaluk())
                .area(a.getArea())
                .state(a.getState())
                .pincode(a.getPincode());
    }
}
