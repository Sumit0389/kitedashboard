package com.kitedash.auth;

import com.kitedash.common.Errors;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AuthServiceTest {
    @Test
    void readsTheTokenFromAPastedRedirectUrl() {
        String url = "http://127.0.0.1:8080/api/auth/callback?action=login&type=login&status=success&request_token=AbC123xyz987TOKEN";
        assertEquals("AbC123xyz987TOKEN", AuthService.extractToken(url));
    }

    @Test
    void acceptsABareToken() {
        assertEquals("AbC123xyz987TOKEN", AuthService.extractToken("  AbC123xyz987TOKEN "));
    }

    @Test
    void rejectsGarbage() {
        assertThrows(Errors.BadRequest.class, () -> AuthService.extractToken("hello world"));
        assertThrows(Errors.BadRequest.class, () -> AuthService.extractToken(""));
    }
}
