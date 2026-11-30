package com.repairshop.saas.masterdata.config;

import com.repairshop.saas.masterdata.security.JwtAuthFilter;
import com.repairshop.saas.masterdata.security.JwtService;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.*;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** /master/** writes are admin-only; catalogue reads stay public; device-identify feedback needs any login. */
@WebMvcTest
@ContextConfiguration(classes = {MasterWriteSecurityTest.StubController.class, SecurityConfig.class, JwtAuthFilter.class, JwtService.class})
@TestPropertySource(properties = "app.jwt.secret=" + MasterWriteSecurityTest.SECRET)
class MasterWriteSecurityTest {

    static final String SECRET = "test-secret-test-secret-test-secret-0123456789";

    @Autowired MockMvc mvc;
    @MockitoBean org.springframework.jdbc.core.JdbcTemplate jdbc;

    @RestController
    static class StubController {
        @GetMapping("/master/colors") String list() { return "[]"; }
        @PostMapping("/master/colors") String create() { return "{}"; }
        @PutMapping("/master/colors/{id}") String update(@PathVariable String id) { return "{}"; }
        @PatchMapping("/master/colors/{id}") String patch(@PathVariable String id) { return "{}"; }
        @DeleteMapping("/master/colors/{id}") String delete(@PathVariable String id) { return "{}"; }
        @PostMapping("/master/device-identify/{id}/feedback") String feedback(@PathVariable String id) { return "{}"; }
    }

    private static String token(String role) {
        return "Bearer " + Jwts.builder().subject(UUID.randomUUID().toString()).claim("roles", List.of(role))
                .issuedAt(new Date()).expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();
    }

    @Test
    void readsArePublic() throws Exception {
        mvc.perform(get("/master/colors")).andExpect(status().isOk());
    }

    @Test
    void writesNeedAdmin() throws Exception {
        for (var req : List.of(post("/master/colors"), put("/master/colors/1"), patch("/master/colors/1"), delete("/master/colors/1"))) {
            mvc.perform(req.contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
        }
        for (String role : List.of("SHOP_OWNER", "TECHNICIAN", "CUSTOMER")) {
            mvc.perform(post("/master/colors").header("Authorization", token(role)).contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andExpect(status().isForbidden());
        }
        for (String role : List.of("ADMIN", "SUPER_ADMIN")) {
            mvc.perform(post("/master/colors").header("Authorization", token(role)).contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andExpect(status().isOk());
            mvc.perform(delete("/master/colors/1").header("Authorization", token(role))).andExpect(status().isOk());
        }
    }

    @Test
    void deviceIdentifyFeedbackNeedsAnyLogin() throws Exception {
        mvc.perform(post("/master/device-identify/x/feedback").contentType(MediaType.APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
        mvc.perform(post("/master/device-identify/x/feedback").header("Authorization", token("CUSTOMER")).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isOk());
    }
}
