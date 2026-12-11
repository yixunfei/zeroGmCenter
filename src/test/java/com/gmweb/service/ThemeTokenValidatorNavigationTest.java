package com.gmweb.service;

import static org.assertj.core.api.Assertions.*;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ThemeTokenValidatorNavigationTest {
  @Test void existingApprovalAndNewSupportEntriesCanBePublishedWithoutTruncatingOtherModules() {
    var validator = new ThemeTokenValidator();
    assertThatCode(() -> validator.validate(Map.of("navigation", List.of("export-approvals", "support-tickets", "security")))).doesNotThrowAnyException();
    assertThatCode(() -> validator.validate(Map.of("navigation", ThemeTokenValidator.NAVIGATION))).doesNotThrowAnyException();
    assertThatThrownBy(() -> validator.validate(Map.of("navigation", List.of("unknown-route")))).isInstanceOf(IllegalArgumentException.class);
  }
}
