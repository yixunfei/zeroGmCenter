package com.gmweb.datasource.elastic;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.json.JsonData;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import co.elastic.clients.transport.rest_client.RestClientTransport;
import com.gmweb.datasource.*;
import com.gmweb.datasource.DataContract.*;
import jakarta.annotation.PostConstruct;
import java.io.StringReader;
import org.apache.http.HttpHost;
import org.apache.http.auth.AuthScope;
import org.apache.http.auth.UsernamePasswordCredentials;
import org.apache.http.impl.client.BasicCredentialsProvider;
import org.elasticsearch.client.RestClient;
import org.springframework.stereotype.Component;

@Component
public class ElasticsearchConnector implements DataConnector {
  @Override public ConnectorType type() { return ConnectorType.ELASTICSEARCH; }
  @Override public Capability capability() {
    return new Capability(type(), "Elasticsearch", true, true, true, true, true, "索引映射和结构化搜索，支持嵌套筛选，区分 text 与 keyword");
  }
  @PostConstruct void initializeSearchCodecs() {
    // Load the SDK's lazy JSON codecs before the first concurrent preview. This uses only local JSON.
    SearchRequest.of(request -> request.index("gmweb-codec").withJson(new StringReader("""
        {"_source":{"includes":["id"]},"query":{"bool":{"filter":[{"range":{"id":{"gte":1}}}]}},
         "size":1,"sort":[{"id":{"order":"asc"}}],"track_total_hits":false}
        """)));
    var mapper = new JacksonJsonpMapper();
    try (var parser = mapper.jsonProvider().createParser(new StringReader("""
        {"took":0,"timed_out":false,"_shards":{"total":1,"successful":1,"failed":0},
         "hits":{"hits":[{"_index":"gmweb-codec","_id":"1","_source":{"id":1}}]}}
        """))) {
      SearchResponse.createSearchResponseDeserializer(JsonData._DESERIALIZER).deserialize(parser, mapper);
    }
  }
  @Override public Session open(ConnectionSettings settings, String password, long tenant) {
    BasicCredentialsProvider credentials = new BasicCredentialsProvider();
    credentials.setCredentials(AuthScope.ANY, new UsernamePasswordCredentials(settings.username(), password));
    RestClient rest = RestClient.builder(HttpHost.create(settings.endpoint()))
        .setHttpClientConfigCallback(builder -> builder.setDefaultCredentialsProvider(credentials)
            .setMaxConnTotal(3).setMaxConnPerRoute(3))
        .setRequestConfigCallback(builder -> builder.setConnectTimeout(settings.timeoutSeconds() * 1000)
            .setSocketTimeout(settings.timeoutSeconds() * 1000).setConnectionRequestTimeout(settings.timeoutSeconds() * 1000))
        .build();
    RestClientTransport transport = new RestClientTransport(rest, new JacksonJsonpMapper());
    return new ElasticsearchSession(settings, new ElasticsearchClient(transport), transport);
  }
}
