package com.sujistudy.auth;

import com.sujistudy.entity.User;
import com.sujistudy.mapper.UserMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class RootAccountInitializerTest {
    private final UserMapper users = mock(UserMapper.class);
    private final PasswordHasher hasher = new PasswordHasher();
    private final String initialPassword = UUID.randomUUID().toString();

    @Test
    void createsRootOnceAndPreservesPasswordOnLaterStartup() {
        new RootAccountInitializer(users, hasher, initialPassword).run(null);
        var inserted = ArgumentCaptor.forClass(User.class);
        verify(users).insert(inserted.capture());
        User root = inserted.getValue();
        assertEquals("root", root.getUsername());
        assertEquals("ADMIN", root.getRole());
        assertNull(root.getEmail());
        assertTrue(hasher.verify(initialPassword, root.getPasswordHash()));

        when(users.selectByUsername("root")).thenReturn(root);
        String nextPassword = UUID.randomUUID().toString();
        new RootAccountInitializer(users, hasher, nextPassword).run(null);

        assertFalse(hasher.verify(nextPassword, root.getPasswordHash()));
        verify(users, times(2)).selectByUsername("root");
        verifyNoMoreInteractions(users);
    }

    @Test
    void missingPasswordSkipsCreation() {
        new RootAccountInitializer(users, hasher, " ").run(null);

        verify(users, never()).insert(any(User.class));
    }

    @Test
    void concurrentInitializationLeavesExistingRowInPlace() {
        when(users.insert(any(User.class))).thenThrow(new DuplicateKeyException("fixture duplicate"));

        assertDoesNotThrow(() -> new RootAccountInitializer(users, hasher, initialPassword).run(null));
        verify(users).insert(any(User.class));
    }

    @Test
    void existingOrdinaryAccountIsNeverPromoted() {
        User existing = new User();
        existing.setUsername("root");
        existing.setRole("USER");
        when(users.selectByUsername("root")).thenReturn(existing);

        new RootAccountInitializer(users, hasher, initialPassword).run(null);

        assertEquals("USER", existing.getRole());
        verify(users).selectByUsername("root");
        verifyNoMoreInteractions(users);
    }

    @Test
    void skipsRootCreationWhenSystemIsNotInitializedEvenIfPasswordProvided() {
        var uninitialized = new AuthConfigService("local", "open", "jlu.edu.cn", "on", 20);
        assertFalse(uninitialized.config().initialized());

        new RootAccountInitializer(users, hasher, uninitialized, initialPassword).run(null);

        verifyNoInteractions(users);
    }

    @Test
    void createsRootWhenSystemIsAlreadyInitializedAndPasswordProvided() {
        var initialized = new AuthConfigService("local", "open", "jlu.edu.cn", "on");
        assertTrue(initialized.config().initialized());

        new RootAccountInitializer(users, hasher, initialized, initialPassword).run(null);

        verify(users).insert(any(User.class));
    }
}
