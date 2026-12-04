package com.sujistudy.auth;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PasswordHasherTest {
    private final PasswordHasher hasher = new PasswordHasher();

    @Test
    void verifiesPasswordAndRejectsIncorrectPassword() {
        String hash = hasher.hash("test password");

        assertTrue(hash.startsWith("pbkdf2$210000$"));
        assertTrue(hasher.verify("test password", hash));
        assertFalse(hasher.verify("wrong password", hash));
        assertFalse(hasher.verify("test password", "pbkdf2$210000$invalid"));
    }

    @Test
    void generatesDifferentSalts() {
        String first = hasher.hash("test password");
        String second = hasher.hash("test password");

        assertNotEquals(first.split("\\$")[2], second.split("\\$")[2]);
        assertTrue(hasher.verify("test password", second));
    }
}
