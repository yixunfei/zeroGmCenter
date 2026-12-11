package com.gmweb.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import java.net.URI;
import java.util.regex.Pattern;

@Component
public class PluginManifestValidator {
  private static final Pattern KEY=Pattern.compile("[a-z0-9][a-z0-9.-]{0,127}");
  private static final Pattern SEMVER=Pattern.compile("0|[1-9][0-9]*\\.[0-9]+\\.[0-9]+(?:-[0-9A-Za-z.-]+)?");
  private static final Pattern DIGEST=Pattern.compile("[a-fA-F0-9]{64}");
  private final ObjectMapper mapper;
  public PluginManifestValidator(ObjectMapper mapper){this.mapper=mapper;}
  public void validateKey(String key){if(key==null||!KEY.matcher(key).matches())throw new IllegalArgumentException("pluginKey is invalid");}
  public void validateVersion(String version){if(version==null||!SEMVER.matcher(version).matches())throw new IllegalArgumentException("version must be strict semver");}
  public void validateArtifact(String uri,String digest){try{URI u=URI.create(uri);if(!"https".equalsIgnoreCase(u.getScheme())||u.getHost()==null||!u.getHost().endsWith(".registry.example.com"))throw new IllegalArgumentException("artifactUri is not trusted");}catch(IllegalArgumentException e){throw e;}catch(Exception e){throw new IllegalArgumentException("artifactUri is invalid");}if(digest==null||!DIGEST.matcher(digest).matches())throw new IllegalArgumentException("artifactDigest must be sha256");}
  public JsonNode validateManifest(String json,String pluginKey){try{JsonNode root=mapper.readTree(json);if(!root.isObject()||root.size()>10)throw new IllegalArgumentException("manifest is invalid");for(String forbidden:new String[]{"script","html","className","classpath","executable"})if(root.has(forbidden))throw new IllegalArgumentException("manifest contains forbidden field");if(root.has("pluginKey")&&!pluginKey.equals(root.path("pluginKey").asText()))throw new IllegalArgumentException("manifest pluginKey mismatch");if(root.has("modules")&&!root.get("modules").isArray())throw new IllegalArgumentException("modules must be an array");return root;}catch(IllegalArgumentException e){throw e;}catch(Exception e){throw new IllegalArgumentException("manifest JSON is invalid");}}
  public void validatePermission(String permissionKey,String pluginKey){if(permissionKey==null||!permissionKey.startsWith("plugin:"+pluginKey+":"))throw new IllegalArgumentException("plugin permission must be namespaced");}
}
