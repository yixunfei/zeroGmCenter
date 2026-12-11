package com.gmweb.datasource.mongo;

import java.util.List;
import org.bson.Document;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MongoProjectionTest {
  @Test void aSelectedParentSuppliesItsChildrenWithoutACollision() {
    assertThat(MongoSession.projection(List.of("profile.nick", "profile", "profiled.nick")))
        .isEqualTo(new Document("profile", 1).append("profiled.nick", 1).append("_id", 0));
  }

  @Test void projectingPartOfADocumentIdKeepsTheSelectedIdPath() {
    assertThat(MongoSession.projection(List.of("_id.key", "profile.nick", "profile.flags")))
        .isEqualTo(new Document("_id.key", 1).append("profile.nick", 1).append("profile.flags", 1));
  }
}
