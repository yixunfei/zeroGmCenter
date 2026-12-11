package com.gmweb.repo;

import static org.assertj.core.api.Assertions.assertThat;
import static com.gmweb.service.LegacyApprovalRecipients.Status.*;

import org.junit.jupiter.api.Test;

/** Actual MySQL/JPA proxy boundary and committed RBAC change; descriptor is mandatory. */
@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "GM_PLATFORM_MYSQL", matches = ".+")
class LegacyApprovalRecipientsMysqlTest {
  @Test void newSnapshotRevalidatesAnchorsAndCommittedPermissions() throws Exception {
    try (var f = new LegacyApprovalRecipientsFixture(true)) {
      f.reset();
      LegacyApprovalRecipientsH2Test.realRevocation(f);
      var pending = LegacyApprovalRecipientsH2Test.observePending(f);
      f.business.jdbc.update("INSERT INTO scheduled_job_runs VALUES(31,41,10,'SUBMITTED','EXPORT',20,NULL,0,0)");
      assertThat(LegacyApprovalRecipientsH2Test.check(f, pending).status()).isEqualTo(ANCHOR_INVALID);
    }
  }
}
