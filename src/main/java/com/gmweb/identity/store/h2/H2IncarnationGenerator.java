package com.gmweb.identity.store.h2;

import java.util.UUID;

final class H2IncarnationGenerator {
  private H2IncarnationGenerator() {}

  static String next() {
    return UUID.randomUUID().toString();
  }
}
