package com.gmweb.service;

import com.gmweb.model.RedeemCode;
import com.gmweb.repo.RedeemCodeRepository;
import com.gmweb.security.TenantContext;
import org.springframework.stereotype.Service;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@Service
public class RedeemCodeExportService {
  private final RedeemCodeRepository codes;
  public RedeemCodeExportService(RedeemCodeRepository codes) { this.codes = codes; }

  public List<RedeemCode> list(String batch) {
    long tenantId = TenantContext.require();
    return codes.legacyCodes(tenantId, null, batch == null || batch.isBlank() ? null : batch);
  }

  public Map<String, Object> stats() {
    List<RedeemCode> rows = list(null);
    long redeemed = rows.stream().filter(RedeemCode::isRedeemed).count();
    return Map.of("generated", rows.size(), "redeemed", redeemed, "available", rows.size() - redeemed);
  }

  public String csv(List<RedeemCode> rows) {
    return "id,code,batchName,reward,status,redeemed\r\n" + rows.stream().map(code ->
        Stream.of(code.getId(), code.getCode(), code.getBatchName(), code.getReward(), code.getStatus(), code.isRedeemed())
            .map(RedeemCodeExportService::cell).collect(Collectors.joining(",")))
        .collect(Collectors.joining("\r\n"));
  }

  private static String cell(Object value) {
    String text = value == null ? "" : String.valueOf(value);
    if (text.stripLeading().matches("^[=+@-].*") || text.startsWith("\t") || text.startsWith("\r")) text = "'" + text;
    return "\"" + text.replace("\"", "\"\"") + "\"";
  }
}
