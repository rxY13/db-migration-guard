package guard;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ScanTest {
  private static final String UP = "alter table accounts add city varchar(30)",
      DOWN = "alter table accounts drop column city";

  private static boolean hint(Scan.Plan p, String file, String level, String keyword) {
    return p.issues().stream().anyMatch(i -> i.file().equals(file) && i.level().equals(level)
        && i.hint().contains(keyword));
  }

  @Test
  void preserveLastStatementBeforeEndOfLineComment() {
    var p = Scan.check(UP + "; DrOp/**/TABLE accounts -- no newline", "", DOWN + " -- end");
    assertEquals(List.of(UP, "DrOp TABLE accounts"), p.up());
    assertEquals(List.of(DOWN), p.down());
    assertTrue(p.issues().stream().anyMatch(i -> i.number() == 2
        && i.file().equals("up") && i.level().equals("BLOCKER") && i.hint().contains("删除")));
    assertTrue(hint(p, "down", "WARNING", "删除"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"\n", "\r\n", "\r"})
  void handleLineEndingsAndNestedComments(String newline) {
    var p = Scan.check("-- ;" + newline + "AlTeR/* a /* nested */ ; DROP */TABLE accounts"
        + "\tADD -- where" + newline + "city VARCHAR(30)/*end*/;", "", DOWN);
    assertFalse(p.blocked(), p.toString());
    assertEquals(List.of("AlTeR TABLE accounts ADD city VARCHAR(30)"), p.up());
    assertEquals(1, p.issues().size());
  }

  @Test
  void preserveLiteralsWithoutInterpretingThem() {
    String value = "'a  b;'' -- /*x*/ LOCK TABLE t; where (DROP TABLE t), boolean\nserial'";
    var p = Scan.check("create table facts(note varchar(200) default " + value + ")",
        "insert into facts(note) values(" + value + ")", "drop table facts");
    assertFalse(p.blocked(), p.toString());
    assertEquals(1, p.issues().size());
    assertEquals("down", p.issues().getFirst().file());
    assertTrue(p.up().getFirst().contains(value));
    assertTrue(p.seed().getFirst().contains(value));
    assertThrows(UnsupportedOperationException.class, () -> p.up().clear());
  }

  @ParameterizedTest
  @ValueSource(strings = {"/* unclosed /* nested */", "'missing", "\"missing", "\u0060missing",
      "$tag$missing", "/*! executable */", "commit", "begin", "rollback",
      "create table pg_logs(id int)", "create table sql_data(id int)",
      "alter table other.accounts add city int", "drop schema public", "set schema other"})
  void refusedStatementCannotHideBehindValidOne(String statement) {
    var p = Scan.check(UP + ";" + statement, "", DOWN);
    assertTrue(p.blocked(), p.toString());
    assertTrue(p.issues().stream().anyMatch(i -> i.file().equals("up") && i.number() == 2));
  }

  @ParameterizedTest
  @ValueSource(strings = {"lock table orders in exclusive mode", "LoCk/**/TaBlEs accounts write",
      "lock accounts", "select id from accounts for update"})
  void lockHasSpecificDiagnostic(String sql) {
    var p = Scan.check(sql, "", DOWN);
    assertTrue(hint(p, "up", "BLOCKER", "锁"), p.toString());
    assertFalse(hint(p, "up", "BLOCKER", "WHERE"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"AlTeR table t DROP/**/Column x", "alter table t drop x",
      "alter table t add z int, drop column other", "DROP TABLE if exists t"})
  void destructiveChangesAreFlaggedByDirection(String sql) {
    var p = Scan.check(sql, "", sql);
    assertTrue(hint(p, "up", "BLOCKER", "删除"));
    assertTrue(hint(p, "down", "WARNING", "删除"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"city int NOT/**/NuLL", "city int not null default NULL",
      "city int default null not null", "city int not null /* default 1 */",
      "city int not null, add zip int default 1", "city bigint primary key"})
  void nonNullableColumnNeedsItsOwnUsableDefault(String column) {
    assertTrue(hint(Scan.check("alter table t add " + column, "", DOWN), "up", "BLOCKER", "DEFAULT"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"city int not null default 0", "city int default -1 not null",
      "city varchar ( 10 ) not null default 'NULL'", "city varchar(30) default 'not null'",
      "city varchar(8) default 'a,b' not null", "city int", "city boolean not null default false"})
  void validDefaultsAndNullableColumnsPass(String column) {
    var p = Scan.check("alter table accounts add column " + column, "", DOWN);
    assertFalse(p.blocked(), p.toString());
  }

  @Test
  void avoidKeywordSubstringsAndCrossColumnDefaults() {
    var p = Scan.check("create table t(timestamp_log int, identity_code int, active_flag int,"
        + " default_value varchar(80) default 'serial', logged timestamp)", "", "drop table t");
    assertFalse(p.blocked());
    assertEquals(2, p.issues().size());
    assertTrue(hint(p, "up", "WARNING", "TIMESTAMP"));
    assertFalse(hint(p, "up", "WARNING", "自增"));
    var idx = Scan.check("create index ix on accounts ( email )", "", "drop index ix");
    assertFalse(idx.blocked());
    assertTrue(hint(idx, "up", "WARNING", "锁"));
    assertFalse(hint(idx, "down", "WARNING", "删除"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"delete from t where id=1", "update t set a=1 where x in (1,2)",
      "with a as (select x from t) update t set x=1 where id=5"})
  void filteredWritesStayOutsideExecutionWithoutSpuriousWarning(String sql) {
    var p = Scan.check(sql, "", DOWN);
    assertTrue(p.blocked());
    assertFalse(hint(p, "up", "BLOCKER", "WHERE"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"update t set a=$tag$where; drop table x$tag$",
      "delete from t /* WHERE /* nested */ id */", "update t set \"where\"=1",
      "with ids as (select id from t where id=1) delete from t"})
  void onlyAnOuterFilterCounts(String sql) {
    var p = Scan.check(sql, "", DOWN);
    assertEquals(1, p.up().size());
    assertTrue(hint(p, "up", "BLOCKER", "WHERE"));
    assertFalse(hint(p, "up", "BLOCKER", "删除结构"));
  }

  @Test
  void separateDdlAndDataAndCheckSizeLimits() {
    assertTrue(Scan.check("select count(*) from accounts", "", DOWN).blocked());
    assertTrue(Scan.check(UP, "create table t(x int)", DOWN).blocked());
    assertTrue(Scan.check(UP, "select count(*) from public.reviews", DOWN).blocked());
    assertTrue(Scan.check(UP, "", " /*empty*/ ; -- empty").blocked());
    String prefix = "create table t(v varchar(800) default '";
    String exact = prefix + "a".repeat(800 - prefix.length() - 2) + "')";
    assertFalse(Scan.check(exact, "", "drop table t").blocked());
    assertTrue(Scan.check(exact.replace("a'", "aa'"), "", "drop table t").blocked());
    assertTrue(Scan.check(UP + " ".repeat(6000), "", DOWN).blocked());
  }
}
