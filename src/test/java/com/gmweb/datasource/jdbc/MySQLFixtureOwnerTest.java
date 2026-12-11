package com.gmweb.datasource.jdbc;

import java.sql.SQLException;
import java.sql.Statement;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * H05-VERIFIED-CURSOR-FIXTURE-OWNERSHIP-01: controlled-JDBC safety contract of the fixture owner.
 * All cases run on a stubbed admin Statement, so they prove the acquisition/cleanup logic — no
 * pre-emptive DROP, exclusive CREATE, per-resource ownership registration, refusal on collision,
 * no adoption of unknown outcomes, precise independent release — without touching any database.
 * The real-MySQL collision evidence lives in MySQLVerifiedCursorIntegrationTest.
 */
class MySQLFixtureOwnerTest {
  private static final String SCHEMA = "h05_owner_probe";
  private static final String USER = "h05_owner_probe";
  private static final String PASSWORD = "ab".repeat(24); // hex only, matches the whitelist

  private Statement admin;
  private MySQLFixtureOwner owner;

  @BeforeEach void setUp() {
    admin = mock(Statement.class);
    owner = new MySQLFixtureOwner();
  }

  @Test void existingSchemaMarkerIsRefusedWithoutAnyDropOrAdoption() throws SQLException {
    when(admin.execute(startsWith("CREATE DATABASE")))
        .thenThrow(new SQLException("db exists", "42S04", 1007));
    assertThatThrownBy(() -> owner.createDatabase(admin, SCHEMA))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("已存在");
    assertThat(owner.ownedIdentities()).isEmpty();
    assertThat(owner.unresolvedIdentities()).isEmpty();
    owner.release(admin); // nothing owned — release must send no statement at all
    verify(admin, never()).execute(startsWith("DROP"));
  }

  @Test void existingAccountIsRefusedWithoutPasswordResetOrCleanup() throws SQLException {
    when(admin.execute(startsWith("CREATE USER")))
        .thenThrow(new SQLException("user exists", "HY000", 1396));
    assertThatThrownBy(() -> owner.createUser(admin, USER, "%", PASSWORD))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("已存在");
    owner.release(admin);
    verify(admin, never()).execute(startsWith("DROP"));
    verify(admin, never()).execute(startsWith("ALTER"));
    verify(admin, never()).execute(startsWith("SET PASSWORD"));
    verify(admin, never()).execute(startsWith("GRANT"));
  }

  @Test void schemaOwnedButUserCollidesReleasesOnlyTheOwnedSchema() throws SQLException {
    when(admin.execute(anyString())).thenReturn(true);
    when(admin.execute(startsWith("CREATE USER")))
        .thenThrow(new SQLException("user exists", "HY000", 1396));
    owner.createDatabase(admin, SCHEMA);
    assertThatThrownBy(() -> owner.createUser(admin, USER, "%", PASSWORD))
        .isInstanceOf(IllegalStateException.class);
    owner.release(admin);
    verify(admin).execute("DROP DATABASE " + SCHEMA);
    verify(admin, never()).execute(startsWith("DROP USER")); // the colliding account is not ours
  }

  @Test void unknownCreationOutcomeNeverAssumesOwnershipOrCleansUp() throws SQLException {
    when(admin.execute(startsWith("CREATE DATABASE")))
        .thenThrow(new SQLException("connection reset during DDL", "08000", 2013));
    assertThatThrownBy(() -> owner.createDatabase(admin, SCHEMA))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("结果未知");
    assertThat(owner.unresolvedIdentities()).containsExactly("DATABASE " + SCHEMA);
    assertThat(owner.ownedIdentities()).isEmpty();
    owner.release(admin);
    verify(admin, never()).execute(startsWith("DROP")); // no blind retry, no unowned cleanup
  }

  @Test void freshOwnerReleaseIsANoOp() throws SQLException {
    owner.release(admin);
    verify(admin, never()).execute(anyString());
  }

  @Test void releaseIsPreciseAndOneFailureNeverSkipsTheRemainingOwnedResource() throws SQLException {
    when(admin.execute(anyString())).thenReturn(true);
    owner.createDatabase(admin, SCHEMA);
    owner.createUser(admin, USER, "%", PASSWORD);
    when(admin.execute(startsWith("DROP DATABASE"))).thenThrow(new SQLException("storage gone"));
    assertThatThrownBy(() -> owner.release(admin)).isInstanceOf(SQLException.class);
    verify(admin).execute("DROP DATABASE " + SCHEMA);
    verify(admin).execute("DROP USER '" + USER + "'@'%'"); // still attempted, independent of the failure
    owner.release(admin); // repeat is safe: the registry cleared, no blind retry
    verify(admin, never()).execute(startsWith("DROP DATABASE " + SCHEMA + " "));
  }
}
