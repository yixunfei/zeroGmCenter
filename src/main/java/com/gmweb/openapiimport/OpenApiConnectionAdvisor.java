package com.gmweb.openapiimport;

import com.gmweb.datasource.ConnectionSettings;
import com.gmweb.datasource.ConnectorType;
import com.gmweb.datasource.DataConnectionService;
import com.gmweb.model.DataSource;
import com.gmweb.model.RemoteConnection;
import com.gmweb.repo.DataSourceRepository;
import com.gmweb.repo.RemoteConnectionRepository;
import com.gmweb.security.TenantContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * 只读连接建议与快照（D06 §3.3/§6.0）：dataSourceId 校验（租户/managed/启用/HTTP_JSON）
 * 与 settings.remoteConnectionId 指向的 RemoteConnection 归属/启用校验；servers 前缀匹配
 * 产出建议。全部为当前租户只读查询——禁止 DataAccessService.fields、connections.lease、
 * 执行期 validate、SecretProvider.resolve/CredentialCipher.decrypt；零网络、零凭据读取。
 */
@Service
public class OpenApiConnectionAdvisor {

    private final DataConnectionService connections;
    private final RemoteConnectionRepository remotes;
    private final DataSourceRepository sources;

    public OpenApiConnectionAdvisor(DataConnectionService connections, RemoteConnectionRepository remotes,
                                    DataSourceRepository sources) {
        this.connections = connections;
        this.remotes = remotes;
        this.sources = sources;
    }

    /** 指定 dataSourceId 时的服务端真实关系快照；不存在/跨租户/禁用/错误类型安全拒绝。 */
    public OpenApiParseContract.DataSourceSnapshot requireSnapshot(long dataSourceId) {
        var source = connections.require(dataSourceId); // 租户内 managed 解析，否则"连接不存在"
        if (!source.isEnabled()) {
            throw new IllegalArgumentException("连接已禁用");
        }
        ConnectionSettings settings = connections.settings(source);
        if (settings.databaseType() != ConnectorType.HTTP_JSON) {
            throw new IllegalArgumentException("仅支持 HTTP_JSON 数据源");
        }
        Long remoteId = settings.remoteConnectionId();
        if (remoteId != null) {
            requireEnabledRemote(source.getTenantId(), remoteId);
        }
        return new OpenApiParseContract.DataSourceSnapshot(source.getId(), source.getConfigVersion(), remoteId);
    }

    /**
     * 当前租户已启用 managed HTTP_JSON DataSource 及其当前租户已启用 RemoteConnection 的建议；
     * 未指定 dataSourceId 时可无匹配，不自动选择首个连接、不伪造单一快照。
     * 配置损坏的既有数据源仅跳过（建议不构成失败面）；显式指定的校验见 requireSnapshot。
     */
    public List<OpenApiParseContract.DataSourceSuggestion> suggestions(Set<String> serverEndpoints) {
        if (serverEndpoints.isEmpty()) {
            return List.of();
        }
        long tenant = TenantContext.require();
        List<OpenApiParseContract.DataSourceSuggestion> suggestions = new ArrayList<>();
        for (DataSource source : sources.findByTenantId(tenant)) {
            if (!"MANAGED".equals(source.getSourceType()) || !source.isEnabled()) {
                continue;
            }
            ConnectionSettings settings;
            try {
                settings = connections.settings(source);
            } catch (IllegalStateException e) {
                continue; // 配置损坏的连接不参与建议，也不放大为整文档失败
            }
            if (settings.databaseType() != ConnectorType.HTTP_JSON || settings.remoteConnectionId() == null) {
                continue;
            }
            RemoteConnection remote = remotes.findByTenantIdAndId(tenant, settings.remoteConnectionId())
                    .filter(RemoteConnection::isEnabled).orElse(null);
            if (remote == null) {
                continue;
            }
            if (serverEndpoints.contains(OpenApiEndpointSanitizer.endpoint(remote.getBaseUrl()))) {
                suggestions.add(new OpenApiParseContract.DataSourceSuggestion(
                        source.getId(), source.getConfigVersion(), settings.remoteConnectionId()));
            }
        }
        return suggestions;
    }

    private void requireEnabledRemote(long tenant, long remoteId) {
        RemoteConnection remote = remotes.findByTenantIdAndId(tenant, remoteId)
                .orElseThrow(() -> new IllegalArgumentException("远端连接不存在或已禁用"));
        if (!remote.isEnabled()) {
            throw new IllegalArgumentException("远端连接不存在或已禁用");
        }
    }

    /** 文档 servers 的脱敏端点集合（scheme://host:port），供匹配；清洗失败的条目丢弃。 */
    public static java.util.Set<String> serverEndpoints(OpenApiNode resolvedRoot) {
        java.util.Set<String> endpoints = new java.util.LinkedHashSet<>();
        OpenApiNode servers = resolvedRoot.field("servers");
        if (servers == null || !servers.isArray()) {
            return endpoints;
        }
        for (int i = 0; i < servers.itemCount(); i++) {
            OpenApiNode server = servers.items().get(i);
            if (server == null || !server.isObject()) {
                continue;
            }
            OpenApiNode url = server.field("url");
            if (url == null || !url.isString()) {
                continue;
            }
            String endpoint = OpenApiEndpointSanitizer.endpoint(url.scalarText());
            if (endpoint != null) {
                endpoints.add(endpoint.toLowerCase(Locale.ROOT));
            }
        }
        return endpoints;
    }
}
