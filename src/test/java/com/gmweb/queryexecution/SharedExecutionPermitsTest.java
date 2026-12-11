package com.gmweb.queryexecution;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.gmweb.security.TenantContext;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class SharedExecutionPermitsTest {
  @TempDir Path root;

  @AfterEach void clearIdentity() {
    TenantContext.clear();
    SecurityContextHolder.clearContext();
  }

  @Test void ownerCapacityIsSharedAndTenantBound() throws Exception {
    var first = shared();
    var second = shared();
    var active = new ArrayList<Runnable>();
    try {
      useIdentity(1, "reader");
      for (int index = 0; index < 3; index++) active.add(first.acquire());
      active.add(second.acquire());
      assertAtCapacity(second);

      useIdentity(2, "reader");
      active.add(second.acquire());
      useIdentity(1, "reader");
      active.get(0).run();
      active.get(0).run();
      active.add(second.acquire());
      assertAtCapacity(first);
    } finally {
      active.forEach(Runnable::run);
    }
  }

  @Test void globalCapacityIsSharedAcrossOwnersAndInstances() throws Exception {
    var first = shared();
    var second = shared();
    var active = new ArrayList<Runnable>();
    try {
      for (int owner = 0; owner < 6; owner++) {
        useIdentity(1, "reader-" + owner);
        for (int index = 0; index < 4; index++) active.add((index % 2 == 0 ? first : second).acquire());
      }
      useIdentity(2, "other");
      assertAtCapacity(second);
      active.get(0).run();
      active.add(second.acquire());
      assertAtCapacity(first);
    } finally {
      active.forEach(Runnable::run);
    }
  }

  private ExecutionPermits shared() throws Exception {
    return new ExecutionPermits(root.toString(), true);
  }

  private static void assertAtCapacity(ExecutionPermits permits) {
    assertThatThrownBy(permits::acquire).isInstanceOf(IllegalStateException.class).hasMessageContaining("并发达到上限");
  }

  private static void useIdentity(long tenant, String actor) {
    TenantContext.set(tenant);
    SecurityContextHolder.getContext().setAuthentication(
        new UsernamePasswordAuthenticationToken(actor, null, List.of()));
  }
}
