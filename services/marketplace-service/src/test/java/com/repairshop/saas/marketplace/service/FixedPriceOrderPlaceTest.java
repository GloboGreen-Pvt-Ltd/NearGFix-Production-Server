package com.repairshop.saas.marketplace.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.repairshop.saas.marketplace.entity.MarketplaceOrder;
import com.repairshop.saas.marketplace.entity.MarketplaceProduct;
import com.repairshop.saas.marketplace.repository.MarketplaceOrderRepository;
import com.repairshop.saas.marketplace.repository.MarketplaceProductRepository;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Checkout regressions (scenarios K / M / E / C): idempotent retry, no own-product purchase, 20 km home delivery. */
class FixedPriceOrderPlaceTest {
    final MarketplaceOrderRepository orders = mock(MarketplaceOrderRepository.class);
    final MarketplaceProductRepository products = mock(MarketplaceProductRepository.class);
    final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    final UUID buyer = UUID.randomUUID();
    final UUID shop = UUID.randomUUID();

    FixedPriceOrderService svc() throws Exception {
        FixedPriceOrderService s = Mockito.mock(FixedPriceOrderService.class, withSettings().defaultAnswer(CALLS_REAL_METHODS));
        for (Field f : FixedPriceOrderService.class.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
            f.setAccessible(true);
            f.set(s, f.getType() == MarketplaceOrderRepository.class ? orders : f.getType() == MarketplaceProductRepository.class ? products
                    : f.getType() == JdbcTemplate.class ? jdbc : f.getType() == ObjectMapper.class ? new ObjectMapper() : mock(f.getType()));
        }
        when(products.findById(any())).thenReturn(Optional.empty());
        when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(List.of());
        when(jdbc.queryForList(anyString(), (Object) any())).thenReturn(List.of());
        return s;
    }

    Map<String, Object> body(String key) {
        Map<String, Object> b = new HashMap<>();
        b.put("idempotencyKey", key);
        b.put("productId", UUID.randomUUID().toString());
        b.put("quantity", 1);
        b.put("fulfilmentType", "VISIT_SHOP");
        b.put("expectedUnitPrice", "5000");
        return b;
    }

    MarketplaceProduct product(UUID seller) {
        MarketplaceProduct p = mock(MarketplaceProduct.class);
        when(p.getShopId()).thenReturn(shop);
        when(p.getStatus()).thenReturn("ACTIVE");
        when(p.getSellerUserId()).thenReturn(seller);
        when(p.getPrice()).thenReturn(new BigDecimal("5000"));
        when(p.getQuantity()).thenReturn(1);
        when(p.getSoldQuantity()).thenReturn(0);
        return p;
    }

    @Test
    void retryWithSameKeyReturnsTheSameOrderAndNeverTouchesStock() throws Exception {
        FixedPriceOrderService s = svc();
        MarketplaceOrder prior = MarketplaceOrder.builder().id(UUID.randomUUID()).orderNumber("BO-1").productId(UUID.randomUUID())
                .shopId(shop).customerUserId(buyer).status("PLACED").quantity(1).unitPrice(new BigDecimal("5000")).totalAmount(new BigDecimal("5000")).build();
        when(orders.findByCustomerUserIdAndIdempotencyKey(buyer, "k1")).thenReturn(Optional.of(prior));
        Map<String, Object> r = s.place(buyer, body("k1"));
        assertEquals(prior.getId(), r.get("id"));
        verify(products, never()).findByIdForUpdate(any());
        verify(orders, never()).save(any());
    }

    @Test
    void shopCannotBuyItsOwnProduct() throws Exception {
        FixedPriceOrderService s = svc();
        when(orders.findByCustomerUserIdAndIdempotencyKey(any(), any())).thenReturn(Optional.empty());
        MarketplaceProduct p = product(buyer);
        when(products.findByIdForUpdate(any())).thenReturn(Optional.of(p));
        ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> s.place(buyer, body("k2")));
        assertEquals(403, e.getStatusCode().value());
        verify(products, never()).save(any());
    }

    @Test
    void homeDeliveryBeyond20KmIsRefused() {
        assertTrue(FixedPriceOrderService.km(13.0827, 80.2707, 12.9716, 77.5946) > 250);   // Chennai → Bengaluru
        assertTrue(FixedPriceOrderService.km(13.0827, 80.2707, 13.0900, 80.2800) < 2);
        assertEquals(20, (int) FixedPriceOrderService.MAX_DELIVERY_KM);
    }
}
