package com.company.supersetimporter;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
class SecurityIntegrationTest {

    private static final Path DIR;

    static {
        try {
            DIR = Files.createTempDirectory("importer-security-test-");
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("importer.profiles-file", () -> DIR.resolve("profiles.json").toString());
        r.add("importer.db-file", () -> DIR.resolve("importer").toString());
        r.add("importer.uploads-dir", () -> DIR.resolve("uploads").toString());
        r.add("importer.logs-dir", () -> DIR.resolve("logs").toString());
        r.add("importer.secret-key-file", () -> DIR.resolve("secret.key").toString());
        r.add("importer.remember-key-file", () -> DIR.resolve("remember.key").toString());
        r.add("importer.auth-hash-file", () -> DIR.resolve("auth.hash").toString());
        r.add("importer.username", () -> "admin");
        r.add("importer.password", () -> "s3cret");
    }

    @Autowired
    MockMvc mvc;

    @Test
    void unauthenticatedApiReturns401Json() throws Exception {
        mvc.perform(get("/api/version"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error").value("unauthorized"));
        mvc.perform(get("/api/changelog"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error").value("unauthorized"));
    }

    @Test
    void unauthenticatedSharedAssetsArePublicButApiStillRequiresAuth() throws Exception {
        mvc.perform(get("/assets/theme.css"))
                .andExpect(status().isOk());
        mvc.perform(get("/assets/theme.js"))
                .andExpect(status().isOk());
        mvc.perform(get("/assets/i18n.js"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/version"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.error").value("unauthorized"));
    }

    @Test
    void loginPostWithoutCsrfIsForbidden() throws Exception {
        mvc.perform(post("/login")
                        .param("username", "admin")
                        .param("password", "s3cret"))
                .andExpect(status().isForbidden());
    }

    @Test
    void loginWithCsrfSetsRememberMeCookieUsableForApi() throws Exception {
        MvcResult page = mvc.perform(get("/login.html")).andReturn();
        Cookie csrf = page.getResponse().getCookie("XSRF-TOKEN");
        assertNotNull(csrf, "XSRF-TOKEN cookie must be set");

        MvcResult login = mvc.perform(post("/login")
                        .cookie(csrf)
                        .param("_csrf", csrf.getValue())
                        .param("username", "admin")
                        .param("password", "s3cret"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/"))
                .andReturn();
        Cookie remember = login.getResponse().getCookie("SUPERSET_IMPORTER_REMEMBER");
        assertNotNull(remember, "remember-me cookie must be set");

        mvc.perform(get("/api/version").cookie(remember))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.version").exists());
        mvc.perform(get("/api/changelog").cookie(remember))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].version").exists())
                .andExpect(jsonPath("$[0].changes").isArray());
    }
}
