package com.gmweb.service;

import com.gmweb.model.Game;
import com.gmweb.model.GameEnvironment;
import com.gmweb.model.Zone;
import com.gmweb.repo.GameEnvironmentRepository;
import com.gmweb.repo.GameRepository;
import com.gmweb.repo.ZoneRepository;
import com.gmweb.security.AuthorizationService;
import com.gmweb.security.TenantContext;
import com.gmweb.web.OperationConflictException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ServerImportService {
  static final String HEADER = "name\tregion\tcapacity\ttags\tsortOrder";
  private static final int MAX_ROWS = 50;
  private static final int MAX_TEXT_LENGTH = 40_000;
  private final ZoneRepository zones;
  private final GameRepository games;
  private final GameEnvironmentRepository environments;
  private final ServerStatusService servers;
  private final AuthorizationService access;

  public ServerImportService(ZoneRepository zones, GameRepository games, GameEnvironmentRepository environments,
      ServerStatusService servers, AuthorizationService access) {
    this.zones = zones;
    this.games = games;
    this.environments = environments;
    this.servers = servers;
    this.access = access;
  }

  @Transactional(readOnly = true)
  public Preview preview(Draft draft, Authentication actor) {
    return prepare(draft, environment(draft, actor, false));
  }

  @Transactional
  public Result apply(Confirmation confirmation, Authentication actor) {
    if (confirmation == null || confirmation.stamp() == null)
      throw new IllegalArgumentException("请先预览区服导入");
    Draft draft = confirmation.draft();
    GameEnvironment environment = environment(draft, actor, true);
    Preview plan = prepare(draft, environment);
    if (!plan.valid() || !confirmation.stamp().equals(plan.stamp()))
      throw new OperationConflictException("导入内容、环境或现有区服有变化，请重新预览");

    List<Long> created = new ArrayList<>();
    for (Row row : plan.rows()) {
      Map<String, Object> fields = new LinkedHashMap<>();
      fields.put("name", row.name());
      fields.put("region", row.region());
      fields.put("capacity", row.capacity());
      fields.put("sortOrder", row.sortOrder());
      fields.put("tags", row.tags());
      fields.put("gameId", environment.getGameId());
      fields.put("environmentId", environment.getId());
      Zone zone = servers.save(null, fields, actor.getName());
      created.add(zone.getId());
    }
    return new Result(created);
  }

  private GameEnvironment environment(Draft draft, Authentication actor, boolean lock) {
    if (draft == null || draft.environmentId() <= 0 || draft.text() == null || draft.text().length() > MAX_TEXT_LENGTH)
      throw new IllegalArgumentException("请选择环境并提交不超过 40000 字符的区服清单");
    if (TenantContext.zoneId() != null || (TenantContext.environmentId() != null
        && TenantContext.environmentId() != draft.environmentId())) throw new AccessDeniedException("区服导入超出当前环境");
    long tenant = TenantContext.require();
    long id = draft.environmentId();
    GameEnvironment environment = (lock ? environments.lockForZoneImport(tenant, id) : environments.findByTenantIdAndId(tenant, id))
        .orElseThrow(() -> new AccessDeniedException("区服导入环境不可用"));
    Long game = environment.getGameId();
    if ((TenantContext.gameId() != null && !TenantContext.gameId().equals(game))
        || !access.hasResourcePermission(actor, "config:write", game, id, null))
      throw new AccessDeniedException("缺少此环境的区服配置权限");
    if (!environment.isEnabled() || games.findByTenantIdAndId(tenant, game).filter(Game::isEnabled).isEmpty())
      throw new IllegalArgumentException("游戏或环境已停用");
    return environment;
  }

  private Preview prepare(Draft draft, GameEnvironment environment) {
    String[] lines = draft.text().replaceFirst("^\uFEFF", "").split("\\R", -1);
    if (!HEADER.equals(lines[0])) throw new IllegalArgumentException("清单首行必须包含模板中的五列");
    List<Row> rows = new ArrayList<>();
    Set<String> names = new HashSet<>();
    for (int i = 1; i < lines.length; i++) {
      if (lines[i].isBlank()) continue;
      if (rows.size() == MAX_ROWS) throw new IllegalArgumentException("一次最多导入 50 个区服");
      rows.add(parseRow(lines[i], i + 1, names));
    }
    if (rows.isEmpty()) throw new IllegalArgumentException("请提供至少一个区服");
    if (!names.isEmpty()) {
      var conflicts = zones.findImportNameConflicts(environment.getTenantId(), environment.getId(), names);
      rows.replaceAll(row -> row.error() == null && conflicts.contains(nameKey(row.name()))
          ? new Row(row.line(), row.name(), row.region(), row.capacity(), row.tags(), row.sortOrder(), "环境中已有同名区服")
          : row);
    }
    boolean valid = rows.stream().allMatch(row -> row.error() == null);
    return new Preview(List.copyOf(rows), valid, valid ? stamp(draft.text(), environment) : null);
  }

  private static Row parseRow(String text, int line, Set<String> names) {
    String[] cells = text.split("\t", -1);
    String name = cells[0].strip();
    if (cells.length != 5) return new Row(line, name, "", 0, "", 0, "需要五列，请用制表符分隔");
    String region = cells[1].strip();
    String tags = cells[3].strip();
    try {
      int capacity = integer(cells[2], 100_000_000);
      int order = integer(cells[4], 100_000);
      String error = null;
      if (name.isBlank() || name.length() > 100 || region.isBlank() || region.length() > 100 || tags.length() > 500
          || text.codePoints().anyMatch(code -> code != '\t' && Character.isISOControl(code)))
        error = "名称和区域必填，各最多 100 字符，标签最多 500 字符";
      else if (!names.add(nameKey(name))) error = "清单中已有同名区服";
      return new Row(line, name, region, capacity, tags, order, error);
    } catch (NumberFormatException invalid) {
      return new Row(line, name, region, 0, tags, 0, "容量或排序超出范围，请填写非负整数");
    }
  }

  private static int integer(String text, int maximum) {
    if (text.isBlank()) return 0;
    int value = Integer.parseInt(text.strip());
    if (value < 0 || value > maximum) throw new NumberFormatException();
    return value;
  }

  private static String nameKey(String name) {
    return name.toLowerCase(Locale.ROOT);
  }

  private static String stamp(String text, GameEnvironment environment) {
    String input = environment.getTenantId() + ":" + environment.getGameId() + ":" + environment.getId()
        + ":" + environment.getVersion() + "\n" + text;
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException unavailable) {
      throw new IllegalStateException(unavailable);
    }
  }

  public record Draft(long environmentId, String text) {}
  public record Confirmation(Draft draft, String stamp) {}
  public record Row(int line, String name, String region, int capacity, String tags, int sortOrder, String error) {}
  public record Preview(List<Row> rows, boolean valid, String stamp) {}
  public record Result(List<Long> createdIds) {}
}
