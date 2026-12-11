package com.gmweb.datasource.mongo;

import com.gmweb.datasource.*;
import com.gmweb.datasource.DataContract.*;
import com.mongodb.*;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.connection.TransportSettings;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.util.concurrent.DefaultThreadFactory;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

@Component
public class MongoConnector implements DataConnector {
  @Override public ConnectorType type() { return ConnectorType.MONGODB; }
  @Override public Capability capability() {
    return new Capability(type(), "MongoDB", true, true, true, true, true, "集合与采样字段，支持结构化只读过滤");
  }
  @Override public Session open(ConnectionSettings settings, String password, long tenant) {
    String auth = settings.authDatabase() == null || settings.authDatabase().isBlank() ? settings.databaseName() : settings.authDatabase();
    // The driver's Netty transport can interrupt a blocked synchronous getMore.
    var eventLoop = new NioEventLoopGroup(1, new DefaultThreadFactory("gmweb-mongo", true));
    MongoClient client = null;
    try {
      MongoClientSettings configuration = MongoClientSettings.builder()
          .credential(MongoCredential.createCredential(settings.username(), auth, password.toCharArray()))
          .applyToClusterSettings(builder -> builder.hosts(List.of(new ServerAddress(settings.host(), settings.port())))
              .serverSelectionTimeout(settings.timeoutSeconds(), TimeUnit.SECONDS))
          .applyToConnectionPoolSettings(builder -> builder.maxSize(3).minSize(0).maxWaitTime(settings.timeoutSeconds(), TimeUnit.SECONDS))
          .applyToSocketSettings(builder -> builder.connectTimeout(settings.timeoutSeconds(), TimeUnit.SECONDS)
              .readTimeout(settings.timeoutSeconds(), TimeUnit.SECONDS))
          .applyToSslSettings(builder -> builder.enabled(settings.tls()))
          .transportSettings(TransportSettings.nettyBuilder().eventLoopGroup(eventLoop).build())
          .retryWrites(false).build();
      client = MongoClients.create(configuration);
      return new MongoSession(settings, client, eventLoop);
    } catch (RuntimeException | Error failure) {
      try {
        if (client != null) client.close();
      } catch (RuntimeException cleanupFailure) {
        failure.addSuppressed(cleanupFailure);
      } finally {
        eventLoop.shutdownGracefully();
      }
      throw failure;
    }
  }
}
