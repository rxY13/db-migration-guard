package guard;

import java.util.*;
import java.util.regex.*;

class Scan {
  record Issue(String level, String file, int number, String hint) {}

  record Plan(List<String> up, List<String> seed, List<String> down, List<Issue> issues) {
    Plan {
      up = List.copyOf(up);
      seed = List.copyOf(seed);
      down = List.copyOf(down);
      issues = List.copyOf(issues);
    }

    boolean blocked() {
      return issues.stream().anyMatch(i -> i.level.equals("BLOCKER"));
    }
  }

  static final int MAX_SCRIPT = 6000;
  private static final String ID = "[a-z][a-z0-9_]{0,49}",
      VALUE = "(?:-?[0-9]+|true|false|null|'(?:[^'\\\\]|'')*+')",
      TYPE = "(?:int|integer|bigint|boolean|timestamp|varchar *\\( *[1-9][0-9]{0,3} *\\))",
      DEFAULT = " default " + VALUE,
      COL =
          ID
              + " "
              + TYPE
              + "(?: not null(?:" + DEFAULT + ")?|" + DEFAULT + "(?: not null)?)?"
              + "(?: primary key| unique| references " + ID + " *\\( *" + ID + " *\\))?",
      LIST = " *\\( *" + ID + "(?: *, *" + ID + ")* *\\)",
      DDL =
          "(?:create table "
              + ID
              + " *\\( *" + COL + "(?: *, *" + COL + ")* *\\)|alter table "
              + ID
              + " (?:add (?:column )?" + COL + "|drop column " + ID
              + ")|create (?:unique )?index " + ID + " on " + ID + LIST
              + "|drop (?:table|index) " + ID + ")",
      FILTER = " where " + ID + " *= *" + VALUE,
      SAMPLE =
          "(?:insert into " + ID + LIST
              + " values *\\( *" + VALUE + "(?: *, *" + VALUE + ")* *\\)"
              + "|select count *\\( *\\* *\\) from " + ID + "(?:" + FILTER + ")?)";

  private static final Pattern ALLOWED = Pattern.compile(DDL, Pattern.CASE_INSENSITIVE),
      DATA = Pattern.compile(SAMPLE, Pattern.CASE_INSENSITIVE),
      RESERVED = Pattern.compile("\\b(?:pg_|sql_)"),
      DOLLAR = Pattern.compile("\\$(?:[a-zA-Z_][a-zA-Z_0-9]*)?\\$"),
      DML = Pattern.compile("\\(|\\)|\\b(?:update|delete|where|select|insert)\\b"),
      LOCK = Pattern.compile("^(?:lock\\b|select\\b.*\\bfor (?:no key )?(?:update|share)\\b)"),
      ALTER = Pattern.compile("^alter table (?:if exists )?(?:only )?\\S+ (.+)$"),
      DROP = Pattern.compile("^drop (?!constraint\\b|index\\b|key\\b|primary\\b|foreign\\b)"),
      REQUIRED = Pattern.compile("\\b(?:not null|primary key)\\b"),
      NO_DEFAULT = Pattern.compile("\\bdefault null\\b"),
      HAS_DEFAULT = Pattern.compile("\\bdefault\\b"),
      AUTO = Pattern.compile("\\b(?:auto_increment|serial|bigserial|identity)\\b"),
      BOOL = Pattern.compile("^(?:bool|boolean|tinyint)\\b"),
      TIMESTAMP = Pattern.compile("^timestamp\\b"),
      INDEX = Pattern.compile("^create (?:unique )?index\\b"),
      DIALECT_INDEX = Pattern.compile(
          "^drop index .+ on |^create (?:unique )?index concurrently |\\bindex .+\\(.*\\([0-9]+\\)");

  static Plan check(String up, String seed, String down) {
    var issues = new ArrayList<Issue>();
    if ((long) up.length() + seed.length() + down.length() > MAX_SCRIPT)
      return new Plan(List.of(), List.of(), List.of(),
          List.of(new Issue("BLOCKER", "up", 0, "脚本总长度超过 " + MAX_SCRIPT + " 字符")));
    var a = parse(up, "up", issues);
    var b = parse(seed, "seed", issues);
    var c = parse(down, "down", issues);
    if (a.isEmpty()) issues.add(new Issue("BLOCKER", "up", 0, "请提供变更脚本"));
    if (c.isEmpty()) issues.add(new Issue("BLOCKER", "down", 0, "缺少回滚脚本，请补充逆向操作"));
    return new Plan(a, b, c, issues);
  }

  // Preserve literal text for execution. Rules see just one placeholder per quoted token.
  private static List<String> parse(String sql, String file, List<Issue> issues) {
    List<String> out = new ArrayList<>();
    var raw = new StringBuilder();
    var mask = new StringBuilder();
    int depth = 0;
    char quote = 0;
    boolean space = false;
    for (int i = 0; i < sql.length(); i++) {
      char ch = sql.charAt(i), next = i + 1 < sql.length() ? sql.charAt(i + 1) : 0;
      if (quote != 0) {
        raw.append(ch);
        if (ch == quote) {
          if (next == quote) {
            raw.append(next);
            i++;
          } else quote = 0;
        }
        continue;
      }
      if (depth > 0) {
        if (ch == '/' && next == '*') {
          depth++;
          i++;
        } else if (ch == '*' && next == '/') {
          depth--;
          i++;
        }
        continue;
      }
      if (ch == '-' && next == '-') {
        while (i < sql.length() && sql.charAt(i) != '\n' && sql.charAt(i) != '\r') i++;
        space = true;
        continue;
      }
      if (ch == '/' && next == '*') {
        if (sql.startsWith("/*!", i))
          issues.add(new Issue("BLOCKER", file, out.size() + 1, "不支持可执行注释"));
        depth++;
        i++;
        space = true;
        continue;
      }
      if (ch == ';') {
        finish(raw, mask, file, out, issues);
        space = false;
        continue;
      }
      if (Character.isWhitespace(ch)) {
        space = true;
        continue;
      }
      if (space && !raw.isEmpty()) {
        raw.append(' ');
        mask.append(' ');
      }
      space = false;
      if (ch == '$') {
        var delimiter = DOLLAR.matcher(sql).region(i, sql.length());
        if (delimiter.lookingAt()) {
          String tag = delimiter.group();
          int end = sql.indexOf(tag, delimiter.end());
          if (end < 0) {
            issues.add(new Issue("BLOCKER", file, out.size() + 1, "美元引号未闭合"));
            return out;
          }
          raw.append(sql, i, end + tag.length());
          mask.append('?');
          i = end + tag.length() - 1;
          continue;
        }
      }
      raw.append(ch);
      if (ch == '\'' || ch == '"' || ch == '\u0060') {
        quote = ch;
        mask.append('?');
      } else mask.append(ch);
    }
    if (depth != 0 || quote != 0)
      issues.add(new Issue("BLOCKER", file, out.size() + 1, "引号或注释未闭合"));
    else finish(raw, mask, file, out, issues);
    return out;
  }

  private static void finish(StringBuilder raw, StringBuilder mask, String file,
      List<String> out, List<Issue> issues) {
    if (raw.isEmpty()) return;
    String q = raw.toString();
    out.add(q);
    if (q.length() > 800)
      issues.add(new Issue("BLOCKER", file, out.size(), "单句超过 800 字符，请拆分"));
    else inspect(q, mask.toString().toLowerCase(Locale.ROOT), file, out.size(), issues);
    raw.setLength(0);
    mask.setLength(0);
  }

  private static void inspect(String q, String m, String file, int n, List<Issue> issues) {
    java.util.function.BiConsumer<String, String> add =
        (level, hint) -> issues.add(new Issue(level, file, n, hint));
    if (unboundedWrite(m)) add.accept("BLOCKER", "缺少 WHERE，请限定更新或删除范围");
    if (LOCK.matcher(m).find()) add.accept("BLOCKER", "显式加锁可能阻塞并发访问，请拆分锁表操作");
    if (INDEX.matcher(m).find() && !m.contains("index concurrently "))
      add.accept("WARNING", "普通建索引可能阻塞写入，请评估锁等待与变更窗口");

    var alter = ALTER.matcher(m);
    boolean changing = alter.matches();
    boolean dropping = m.startsWith("drop table ");
    String body = "";
    if (changing) body = alter.group(1);
    else if (m.startsWith("create table ") && m.contains("("))
      body = m.substring(m.indexOf('(') + 1, m.endsWith(")") ? m.length() - 1 : m.length());

    // Split only at the outer comma. Each column needs its own DEFAULT check.
    for (int start = 0, depth = 0, i = 0; i <= body.length(); i++) {
      char ch = i == body.length() ? ',' : body.charAt(i);
      if (ch == '(') depth++;
      if (ch == ')') depth--;
      if (ch != ',' || depth != 0) continue;
      String item = body.substring(start, i).trim();
      start = i + 1;
      if (changing) {
        if (DROP.matcher(item).find()) dropping = true;
        if (!item.startsWith("add ")) continue;
        item = item.substring(item.startsWith("add column ") ? 11 : 4);
      }
      if (item.startsWith("key ") || item.startsWith("unique key ")) {
        add.accept("WARNING", "请核对表内 KEY 方言差异");
        continue;
      }
      int split = item.indexOf(' ');
      if (split < 0) continue;
      String definition = item.substring(split + 1);
      boolean hasDefault = HAS_DEFAULT.matcher(definition).find();
      if (changing && REQUIRED.matcher(definition).find()
          && (!hasDefault || NO_DEFAULT.matcher(definition).find()))
        add.accept("BLOCKER", "NOT NULL 补列缺少有效 DEFAULT，请先回填");
      if (TIMESTAMP.matcher(definition).find() && !hasDefault)
        add.accept("WARNING", "MySQL 5.7 的 TIMESTAMP 可能隐式赋值，请明确默认值");
      if (AUTO.matcher(definition).find())
        add.accept("WARNING", "自增语法不同，请分别维护 MySQL AUTO_INCREMENT 和 PostgreSQL IDENTITY");
      if (BOOL.matcher(definition).find())
        add.accept("INFO", "MySQL 布尔值映射为 TINYINT，PostgreSQL 使用 BOOLEAN");
    }
    if (dropping)
      add.accept(file.equals("down") ? "WARNING" : "BLOCKER", "删除结构可能丢失数据，请确认备份与恢复策略");
    if (DIALECT_INDEX.matcher(m).find())
      add.accept("WARNING", "请核对索引前缀、并发建索引与 DROP INDEX 方言差异");
    if (RESERVED.matcher(m).find() || q.indexOf('\0') >= 0
        || !(file.equals("seed") ? DATA : ALLOWED).matcher(q).matches())
      add.accept("BLOCKER", "超出演练语法范围，仅可静态评审，请拆分或改写");
  }

  private static boolean unboundedWrite(String sql) {
    if (!(sql.startsWith("update ") || sql.startsWith("delete ") || sql.startsWith("with ")))
      return false;
    boolean write = false;
    int depth = 0;
    var tokens = DML.matcher(sql);
    while (tokens.find()) {
      switch (tokens.group()) {
        case "(" -> depth++;
        case ")" -> depth--;
        case "update", "delete" -> {
          if (depth == 0) write = true;
        }
        case "select", "insert" -> {
          if (depth == 0 && !write) return false;
        }
        case "where" -> {
          if (depth == 0 && write) return false;
        }
      }
    }
    return write;
  }
}
