package com.leung.auth;

import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import static org.junit.jupiter.api.Assertions.*;

class BootstrapAdminTest {
    @Test void blankBootstrapDoesNotGrantAnyAdditionalAdmin() throws Exception {
        try (StageOneDatabase database = new StageOneDatabase()) {
            new BootstrapAdmin(database.userMapper, database.rbacMapper, "").run(new DefaultApplicationArguments());
            assertEquals(Integer.valueOf(1), database.jdbc.queryForObject(
                    "SELECT COUNT(*) FROM tb_user_role WHERE role_code = 'ADMIN'", Integer.class));
            assertEquals(java.util.Collections.singletonList("USER"), database.repository().roles(1));
        }
    }

    @Test void explicitPhoneIsBootstrappedIdempotently() throws Exception {
        try (StageOneDatabase database = new StageOneDatabase()) {
            BootstrapAdmin bootstrap = new BootstrapAdmin(database.userMapper, database.rbacMapper, "13800000004");
            bootstrap.run(new DefaultApplicationArguments());
            bootstrap.run(new DefaultApplicationArguments());
            Long id = database.jdbc.queryForObject("SELECT id FROM tb_user WHERE phone = '13800000004'", Long.class);
            assertEquals(java.util.Arrays.asList("ADMIN", "USER"), database.repository().roles(id));
            assertEquals(java.util.Collections.singletonList("USER"), database.repository().roles(1));
        }
    }

    @Test void invalidBootstrapPhoneFailsBeforeWriting() throws Exception {
        try (StageOneDatabase database = new StageOneDatabase()) {
            assertThrows(IllegalArgumentException.class,
                    () -> new BootstrapAdmin(database.userMapper, database.rbacMapper, "invalid").run(new DefaultApplicationArguments()));
            assertEquals(Integer.valueOf(3), database.jdbc.queryForObject("SELECT COUNT(*) FROM tb_user", Integer.class));
        }
    }
}
