package com.gmweb.routing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.gmweb.routing.DatasetQueryPlanner.Prepared;
import com.gmweb.routing.RoutingContract.PreviewRequest;
import com.gmweb.security.TenantContext;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Keeps a relative-time preview reference valid across application nodes, subject to live authorization. */
@Component
public final class DatasetDrilldownReceipt {
  private static final String ALGORITHM = "HmacSHA256";
  private static final Pattern FORMAT = Pattern.compile("([1-9][0-9]{0,18})\\.([0-9a-f]{64})");
  private final SecretKeySpec key;
  private final ObjectWriter json;

  DatasetDrilldownReceipt(ObjectMapper mapper, @Value("${app.jwt.secret}") String applicationSecret) {
    json = mapper.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    var master = new SecretKeySpec(applicationSecret.getBytes(StandardCharsets.UTF_8), ALGORITHM);
    key = new SecretKeySpec(mac(master, "gmweb/dataset-drilldown/v1".getBytes(StandardCharsets.UTF_8)), ALGORITHM);
  }

  String issue(Instant reference, PreviewRequest request, Prepared plan, String actor) {
    long millis = reference.toEpochMilli();
    return millis + "." + HexFormat.of().formatHex(signature(millis, request, plan, actor));
  }

  Instant verify(String token, PreviewRequest request, Prepared plan, String actor) {
    var match = FORMAT.matcher(token == null ? "" : token);
    if (!match.matches()) throw invalidResult();
    long millis;
    try {
      millis = Long.parseLong(match.group(1));
    } catch (NumberFormatException invalid) {
      throw invalidResult();
    }
    byte[] actual = HexFormat.of().parseHex(match.group(2));
    if (!MessageDigest.isEqual(actual, signature(millis, request, plan, actor))) throw invalidResult();
    return Instant.ofEpochMilli(millis);
  }

  private byte[] signature(long millis, PreviewRequest request, Prepared plan, String actor) {
    try {
      return mac(key, json.writeValueAsBytes(List.of(millis, TenantContext.require(), actor,
          plan.summary().stamp(), plan.resolvedScope(), request)));
    } catch (JsonProcessingException failure) {
      throw new IllegalArgumentException("查询配置无法生成分组明细凭证");
    }
  }

  private static byte[] mac(SecretKeySpec key, byte[] payload) {
    try {
      var mac = Mac.getInstance(ALGORITHM);
      mac.init(key);
      return mac.doFinal(payload);
    } catch (GeneralSecurityException unavailable) {
      throw new IllegalStateException("无法校验分组明细凭证", unavailable);
    }
  }

  private static IllegalStateException invalidResult() {
    return new IllegalStateException("分组结果已变更或无法核对，请重新运行查询后查看明细");
  }
}
