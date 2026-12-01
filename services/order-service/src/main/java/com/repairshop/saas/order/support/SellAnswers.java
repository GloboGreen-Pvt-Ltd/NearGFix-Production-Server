package com.repairshop.saas.order.support;

import com.repairshop.saas.order.entity.SellOrder;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

/**
 * Everything the customer submitted with a sell request (device, specs, photos, condition answers) — the
 * same data the Customer's "Complete Order" summary shows. No contact details. Master-data names are read
 * with SELECT * so a renamed / missing column never fails the request.
 */
public final class SellAnswers {
    private SellAnswers() {}

    public static Map<String, Object> device(JdbcTemplate jdbc, SellOrder so) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("images", Arrays.asList(so.getFrontImageUrl(), so.getBackImageUrl(), so.getSideImageUrl(), so.getCameraImageUrl(), so.getOtherImageUrl())
                .stream().filter(u -> u != null && u.startsWith("http")).distinct().toList());
        d.put("brandName", name(jdbc, "master_brands", so.getBrandId(), "name"));
        Map<String, Object> model = row(jdbc, "master_models", so.getModelId());
        d.put("modelName", first(model, "name", "model_name"));
        d.put("modelNumber", first(model, "model_number", "model_code", "code"));
        d.put("ramLabel", name(jdbc, "master_ram_options", so.getRamOptionId(), "label", "name", "value"));
        d.put("storageLabel", name(jdbc, "master_storage_options", so.getStorageOptionId(), "label", "name", "value"));
        d.put("color", so.getColor());
        d.put("imei", so.getImei());
        d.put("workingCondition", so.getWorkingCondition());
        d.put("warrantyCode", so.getWarrantyCode());
        d.put("remarks", so.getDeviceConditionSummary());
        UUID id = so.getId();
        d.put("screening", jdbc.queryForList("SELECT question, answer FROM sell_order_screening_answers WHERE sell_order_id = ?", id));
        d.put("conditions", jdbc.queryForList("SELECT group_name AS \"group\", option_label AS \"option\" FROM sell_order_conditions WHERE sell_order_id = ?", id));
        d.put("issues", jdbc.queryForList("SELECT issue_code FROM sell_order_issues WHERE sell_order_id = ?", id).stream()
                .map(m -> m.get("issue_code")).filter(Objects::nonNull).map(String::valueOf).toList());
        d.put("accessories", jdbc.queryForList("SELECT label, accessory_code FROM sell_order_accessories WHERE sell_order_id = ?", id).stream()
                .map(m -> m.get("label") != null ? m.get("label") : m.get("accessory_code")).filter(Objects::nonNull).map(String::valueOf).toList());
        return d;
    }

    private static Map<String, Object> row(JdbcTemplate jdbc, String table, UUID id) {
        if (id == null) return Map.of();
        Integer t = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_name = ?", Integer.class, table);
        if (t == null || t == 0) return Map.of();
        return jdbc.queryForList("SELECT * FROM " + table + " WHERE id = ?", id).stream().findFirst().orElse(Map.of());
    }

    private static String name(JdbcTemplate jdbc, String table, UUID id, String... keys) { return first(row(jdbc, table, id), keys); }

    private static String first(Map<String, Object> r, String... keys) {
        for (String k : keys) if (r.get(k) != null && !String.valueOf(r.get(k)).isBlank()) return String.valueOf(r.get(k));
        return null;
    }
}
