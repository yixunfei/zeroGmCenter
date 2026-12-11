package com.gmweb.service;

import org.junit.jupiter.api.Test;

@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "GM_IDENTITY_D03_PORT", matches = ".+")
class IdentityReadMysqlContractTest {
  @Test void formalV57RecipientIdentityContract() throws Exception { IdentityReadContract.exercise(true); }
}
