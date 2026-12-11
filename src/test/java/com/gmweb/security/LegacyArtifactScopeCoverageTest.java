package com.gmweb.security;

import static org.assertj.core.api.Assertions.assertThat;

import com.gmweb.service.LegacyArtifactScope;
import com.gmweb.service.LegacyExportArtifactFacts.ArtifactScope;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class LegacyArtifactScopeCoverageTest {
  private static final ArtifactScope FULL =
      new ArtifactScope(new LegacyArtifactScope(11L, 22L, 33L), 11L, 22L, 11L);

  @Test
  void fourExactScopesCoverAndDifferentIdsDoNot() {
    assertThat(covers("TENANT", "*", FULL)).isTrue();
    assertThat(covers("GAME", "11", FULL)).isTrue();
    assertThat(covers("ENVIRONMENT", "22", FULL)).isTrue();
    assertThat(covers("ZONE", "33", FULL)).isTrue();
    for (String type : new String[] {"GAME", "ENVIRONMENT", "ZONE"}) {
      assertThat(covers(type, "99", FULL)).isFalse();
    }
  }

  @Test
  void allLegalNullCombinationsRetainExplicitIdSemantics() {
    // All eight legal explicit-ID combinations; parent facts remain captured when children exist.
    for (int mask = 0; mask < 8; mask++) {
      Long game = (mask & 1) == 0 ? null : 11L;
      Long environment = (mask & 2) == 0 ? null : 22L;
      Long zone = (mask & 4) == 0 ? null : 33L;
      var artifact = new ArtifactScope(new LegacyArtifactScope(game, environment, zone),
          environment == null ? null : 11L, zone == null ? null : 22L, zone == null ? null : 11L);
      assertThat(covers("TENANT", "*", artifact)).isTrue();
      assertThat(covers("GAME", "11", artifact)).isEqualTo(game != null);
      assertThat(covers("ENVIRONMENT", "22", artifact)).isEqualTo(environment != null);
      assertThat(covers("ZONE", "33", artifact)).isEqualTo(zone != null);
    }
  }

  @ParameterizedTest
  @MethodSource("invalidSyntax")
  void syntaxIsExact(String type, String key) {
    assertThat(covers(type, key, FULL)).isFalse();
  }

  static Stream<Arguments> invalidSyntax() {
    Stream<Arguments> types = Stream.of(null, "", " ", "game", "Game", "GAME ",
        " GAME", "tenant", "TENANT ", "environment", "zone", "OTHER")
        .map(type -> Arguments.of(type, "11"));
    Stream<Arguments> keys = Stream.of("GAME", "ENVIRONMENT", "ZONE")
        .flatMap(type -> Stream.of(null, "", " ", "*", "+11", "-11", "011", "0",
            "11 ", " 11", "1.1", "1e1", "１１", "11\n",
            "9223372036854775808", "99999999999999999999")
            .map(key -> Arguments.of(type, key)));
    return Stream.concat(Stream.concat(types, keys), Stream.of(null, "", " ", " *", "* ", "11")
        .map(key -> Arguments.of("TENANT", key)));
  }

  @Test
  void positiveLongBoundariesAreAcceptedWithoutTruncation() {
    for (long id : new long[] {1L, Long.MAX_VALUE}) {
      var artifact = new ArtifactScope(new LegacyArtifactScope(id, id, id), id, id, id);
      for (String type : new String[] {"GAME", "ENVIRONMENT", "ZONE"}) {
        assertThat(covers(type, Long.toString(id), artifact)).isTrue();
      }
    }
    assertThat(covers("TENANT", "*", null)).isFalse();
  }

  private static boolean covers(String type, String key, ArtifactScope artifact) {
    return LegacyArtifactScopeCoverage.covers(type, key, artifact);
  }
}
