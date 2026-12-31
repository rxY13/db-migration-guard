package guard;

import java.sql.*;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.stereotype.Service;

@Service
class Sandbox {
  private final DataSource db;
  final boolean h2;

  Sandbox(DataSource db) throws SQLException {
    this.db = db;
    try (var c = db.getConnection()) {
      h2 = c.getMetaData().getDatabaseProductName().equals("H2");
    }
  }

  Connection open() throws SQLException {
    return h2
        ? DriverManager.getConnection("jdbc:h2:mem:;DATABASE_TO_LOWER=TRUE;LOCK_TIMEOUT=1500")
        : db.getConnection();
  }

  record Result(String outcome, long ms, List<String> diff) {}

  Result run(Scan.Plan plan) throws SQLException {
    if (plan.blocked()) return new Result("BLOCKED", 0, List.of());
    long start = System.nanoTime();
    String ns = "mg" + UUID.randomUUID().toString().replace("-", "");
    var diff = new ArrayList<String>();
    String phase = "基线";
    try (var c = open();
        var s = c.createStatement()) {
      // The H2 database disappears on close, even when DDL commits implicitly.
      if (!h2) c.setAutoCommit(false);
      try {
        s.setQueryTimeout(5);
        if (!h2) {
          s.execute("set local lock_timeout = '1500ms'");
          s.execute("set local statement_timeout = '5s'");
        }
        s.execute("create schema " + ns);
        if (h2) c.setSchema(ns);
        else s.execute("set local search_path to " + ns);
        if (!ns.equalsIgnoreCase(c.getSchema())) throw new SQLException("schema mismatch");
        s.execute("create table accounts(id bigint primary key, email varchar(100) unique)");
        s.execute("insert into accounts values(1,'demo@example.org')");
        var before = snapshot(c);
        phase = "up";
        apply(s, plan.up());
        phase = "seed";
        apply(s, plan.seed());
        phase = "down";
        apply(s, plan.down());
        phase = "结构比对";
        var after = snapshot(c);
        after.stream().filter(x -> !before.contains(x)).forEach(x -> diff.add("+ " + x));
        before.stream().filter(x -> !after.contains(x)).forEach(x -> diff.add("- " + x));
      } catch (SQLException e) {
        return new Result(
            "ERROR",
            elapsed(start),
            List.of(
                phase
                    + " 执行失败 · SQLState "
                    + e.getSQLState()
                    + ("02000".equals(e.getSQLState()) ? " 样本计数为零" : "")));
      } finally {
        // Compare the scripted rollback first. Never commit the PostgreSQL rehearsal,
        // including its schema, locks or search_path, even when a statement fails.
        if (!h2) c.rollback();
      }
    }
    return new Result(diff.isEmpty() ? "PASS" : "DRIFT", elapsed(start), diff);
  }

  static long elapsed(long t) {
    return (System.nanoTime() - t) / 1000000;
  }

  static void apply(Statement s, List<String> queries) throws SQLException {
    for (String q : queries)
      if (s.execute(q)) {
        try (var r = s.getResultSet()) {
          if (!r.next() || r.getLong(1) < 1) throw new SQLException("empty", "02000");
        }
      }
  }

  static Set<String> snapshot(Connection c) throws SQLException {
    var m = c.getMetaData();
    String ns = c.getSchema();
    var set = new TreeSet<String>();
    try (var tables = m.getTables(null, ns, "%", new String[] {"TABLE", "BASE TABLE"})) {
      while (tables.next()) {
        String t = tables.getString("TABLE_NAME");
        set.add("TABLE " + t);
        read(
            set,
            "COLUMN " + t,
            m.getColumns(null, ns, t.replace("_", "\\_"), "%"),
            "COLUMN_NAME",
            "TYPE_NAME",
            "COLUMN_SIZE",
            "NULLABLE",
            "COLUMN_DEF",
            "ORDINAL_POSITION");
        read(set, "PK " + t, m.getPrimaryKeys(null, ns, t), "COLUMN_NAME", "KEY_SEQ");
        read(
            set,
            "FK " + t,
            m.getImportedKeys(null, ns, t),
            "FKCOLUMN_NAME",
            "PKTABLE_NAME",
            "PKCOLUMN_NAME",
            "KEY_SEQ",
            "DELETE_RULE",
            "UPDATE_RULE");
        // H2 rebuilds constraint indexes under new names during ALTER TABLE.
        var generated = new HashSet<String>();
        if (m.getDatabaseProductName().equals("H2")) {
          try (var s =
              c.prepareStatement(
                  "select index_name from information_schema.indexes where table_schema=? and"
                      + " table_name=? and is_generated")) {
            s.setString(1, ns);
            s.setString(2, t);
            try (var rows = s.executeQuery()) {
              while (rows.next()) generated.add(rows.getString(1));
            }
          }
        }
        try (var indexes = m.getIndexInfo(null, ns, t, false, false)) {
          while (indexes.next()) {
            String name = indexes.getString("INDEX_NAME");
            set.add(
                "INDEX "
                    + t
                    + " "
                    + (generated.contains(name) ? "[constraint]" : name)
                    + " "
                    + indexes.getString("COLUMN_NAME")
                    + " "
                    + indexes.getBoolean("NON_UNIQUE")
                    + " "
                    + indexes.getInt("ORDINAL_POSITION"));
          }
        }
      }
    }
    return set;
  }

  static void read(Set<String> set, String prefix, ResultSet r, String... fields)
      throws SQLException {
    try (r) {
      while (r.next()) {
        var row = new StringJoiner(" ").add(prefix);
        for (var f : fields) row.add(r.getString(f));
        set.add(row.toString());
      }
    }
  }
}
