package com.gmweb.service;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** Remove only this isolated runtime's SELECT after preflight, then observe the actual query failing. */
class IdentityReadDatabaseFaultTest {
  @Test void h2PermissionAndIdentityQueriesFailClosed() throws Exception { exercise(false); }
  @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "GM_IDENTITY_D03_PORT", matches = ".+")
  @Test void mysqlPermissionAndIdentityQueriesFailClosed() throws Exception { exercise(true); }
  @Test void h2MissingIdentityPrivilegeCannotOverrideSkippedUsers() throws Exception { skipped(false); }
  @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "GM_IDENTITY_D03_PORT", matches = ".+")
  @Test void mysqlMissingIdentityPrivilegeCannotOverrideSkippedUsers() throws Exception { skipped(true); }

  private static void skipped(boolean mysql) throws Exception {
    try (var f = new IdentityReadFixture(mysql)) {
      f.seed(921, 2); f.seed(922, 1);
      f.execute("UPDATE users SET enabled=FALSE WHERE id=922");
      try {
        f.revokeSelect("business_user_incarnation_registry");
        f.disableRoute();
        assertEquals(LegacyApprovalRecipients.Status.DISABLED, f.prepare().status());
        f.configure(921);
        assertEquals(LegacyApprovalRecipients.Status.NO_RECIPIENT, f.prepare().status());
        f.configure(922);
        assertEquals(LegacyApprovalRecipients.Status.NO_RECIPIENT, f.prepare().status());
        f.execute("UPDATE users SET enabled=TRUE WHERE id=922");
        f.execute("UPDATE permissions SET enabled=FALSE WHERE permission_key='config:read'");
        assertEquals(LegacyApprovalRecipients.Status.NO_RECIPIENT, f.prepare().status());
        assertEquals(0, f.identityReads.get());
      } finally { f.grantSelect("business_user_incarnation_registry"); }
    }
  }

  private static void exercise(boolean mysql) throws Exception {
    try (var f = new IdentityReadFixture(mysql)) {
      f.seed(920, 1); f.assign(1, 920); f.configure(920);
      assertEquals(LegacyApprovalRecipients.Status.ELIGIBLE, f.prepare().status());
      int permissionBefore = f.source.permissionQueries.get();
      f.beforeAuthorization = revokeOnce(f, "permissions");
      try {
        assertClosed(f.prepare());
        assertTrue(f.source.permissionQueries.get() > permissionBefore, "the permission query must actually be attempted");
      } finally { f.beforeAuthorization = null; f.grantSelect("permissions"); }
      int identityBefore = f.source.identityQueries.get();
      f.beforeIdentity = revokeOnce(f, "business_user_incarnation_registry");
      try {
        assertClosed(f.prepare());
        assertTrue(f.source.identityQueries.get() > identityBefore, "the identity/registry query must actually be attempted");
      } finally { f.beforeIdentity = null; f.grantSelect("business_user_incarnation_registry"); }
      assertEquals(LegacyApprovalRecipients.Status.ELIGIBLE, f.prepare().status());
      System.out.println("READ-D01 " + (mysql ? "MySQL" : "H2") + " actual permission and identity query failures => PREPARE_FAILED");
    }
  }

  private static Runnable revokeOnce(IdentityReadFixture f, String table) {
    var once = new AtomicBoolean();
    return () -> {
      if (once.compareAndSet(false, true)) {
        try { f.revokeSelect(table); }
        catch (SQLException failure) { throw new IllegalStateException("fixture privilege change failed"); }
      }
    };
  }

  private static void assertClosed(LegacyApprovalRecipientReader.RoutePreparation result) {
    assertEquals(LegacyApprovalRecipients.Status.PREPARE_FAILED, result.status());
    assertTrue(result.recipients().references().isEmpty());
    assertTrue(result.authorizedReferences().isEmpty());
    assertFalse(result.toString().contains("SELECT"));
  }
}
