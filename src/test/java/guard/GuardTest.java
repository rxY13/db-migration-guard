package guard;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariDataSource;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = "server.port=0")
@AutoConfigureMockMvc
class GuardTest {
  @DynamicPropertySource
  static void testDatabase(DynamicPropertyRegistry properties) {
    String url = System.getenv("TEST_DB_URL");
    if (url == null) {
      properties.add("spring.datasource.url",
          () -> "jdbc:h2:mem:test;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
    } else {
      if (!url.matches("jdbc:postgresql://[^/?#]+/db_migration_guard_test"))
        throw new IllegalArgumentException("TEST_DB_URL 必须指向独立的 db_migration_guard_test");
      properties.add("spring.datasource.url", () -> url);
    }
  }

  @Autowired Sandbox box;
  @Autowired JdbcTemplate db;
  @Autowired MockMvc web;
  @Autowired ObjectMapper json;
  static final String UP = "alter table accounts add column city varchar(30)",
      DOWN = "alter table accounts drop column city",
      SEED =
          "insert into accounts(id,email,city) values (2,'x@y','杭州');select count(*) from accounts"
              + " where id=2";

  static Scan.Plan ok() {
    return Scan.check(UP, SEED, DOWN);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "update t set a=1",
        "delete from t /* where */",
        "update t set a='where'",
        "delete from t whereX",
        "update t set a=(select id from b where a=1)"
      })
  void noWhere(String sql) {
    assertTrue(
        Scan.check(sql, "", DOWN).issues().stream().anyMatch(i -> i.hint().contains("WHERE")));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "drop table foo",
        "alter table accounts drop column email",
        "alter table accounts add flag int not null",
        "create schema bad",
        "alter table public.accounts add city int",
        "select 1",
        "/*",
        "'",
        "create table a(id bigint);commit"
      })
  void blocked(String sql) {
    assertTrue(Scan.check(sql, "", DOWN).blocked());
  }

  @ParameterizedTest
  @CsvSource({
    "create table t(id int auto_increment),自增",
    "create table t(x timestamp),隐式",
    "create table t(x boolean),布尔",
    "drop index idx on t,索引",
    "create table t(x serial),自增"
  })
  void dialect(String sql, String hint) {
    assertTrue(Scan.check(sql, "", DOWN).issues().stream().anyMatch(i -> i.hint().contains(hint)));
  }

  @Test
  void missing() {
    assertTrue(Scan.check(UP, "", "-- empty").blocked());
  }

  @Test
  void literals() {
    var p =
        Scan.check(
            "/* drop */ " + UP,
            "insert into accounts(id,email) values (2,'a;''drop table t')",
            DOWN);
    assertFalse(p.blocked());
    assertEquals(1, p.seed().size());
  }

  @Test
  void pass() throws Exception {
    var r = box.run(ok());
    assertEquals("PASS", r.outcome(), r.toString());
  }

  @Test
  void symmetricDdlAndLiteralRoundTrip() throws Exception {
    var p = Scan.check(
        "alter table accounts add city varchar(30) not null default '杭州';"
            + "create index ix_city on accounts ( city );"
            + "create table child_log(id int primary key, aid bigint references accounts(id))",
        "select count ( * ) from accounts where city='杭州';"
            + "insert into accounts ( id, email, city ) values (2,'a;''--/*x*/','A  B');"
            + "select count(*) from accounts where city='A  B'",
        "drop table child_log;drop index ix_city;" + DOWN + " -- last operation");
    assertEquals("PASS", box.run(p).outcome(), p.toString());
    assertReleased();
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {
    "alter table missing add city int | select count(*) from accounts | drop table missing | up",
    "create table changes(id int) | insert into accounts(id) values (1) | drop table changes | seed",
    "create table changes(id int) | select count(*) from reviews | drop table changes | seed",
    "create table changes(id int) | select count(*) from accounts | drop table missing | down"
  })
  void failedRehearsalIsIsolated(String up, String seed, String down, String phase) throws Exception {
    var r = box.run(Scan.check(up, seed, down));
    assertEquals("ERROR", r.outcome(), r.toString());
    assertTrue(r.diff().getFirst().startsWith(phase + " 执行失败 · SQLState "), r.toString());
    assertReleased();
    assertEquals("PASS", box.run(ok()).outcome());
  }

  @Test
  void missingAndLeftoverObjectsReportedTogether() throws Exception {
    var r = box.run(Scan.check(UP, "", "alter table accounts drop column email"));
    assertEquals("DRIFT", r.outcome(), r.toString());
    assertTrue(r.diff().stream().anyMatch(x -> x.startsWith("+ COLUMN accounts city ")));
    assertTrue(r.diff().stream().anyMatch(x -> x.startsWith("- COLUMN accounts email ")));
    assertReleased();
  }

  @Test
  void blockedBeforeExecution() throws Exception {
    var result = box.run(Scan.check(UP + "; lock table accounts", "", DOWN));
    assertEquals(new Sandbox.Result("BLOCKED", 0, List.of()), result);
    assertReleased();
  }

  @Test
  void sampleFails() throws Exception {
    assertEquals(
        "ERROR",
        box.run(Scan.check(UP, "select count(*) from accounts where id=3", DOWN)).outcome());
  }

  @Test
  void column() throws Exception {
    var r = box.run(Scan.check(UP + ";create table t(id int)", "", "drop table t"));
    assertTrue(r.diff().toString().contains("COLUMN accounts city"), r.toString());
  }

  @Test
  void index() throws Exception {
    var r = box.run(Scan.check(UP + ";create unique index ix_email on accounts(email)", "", DOWN));
    assertTrue(r.diff().toString().contains("ix_email"), r.toString());
  }

  @Test
  void keys() throws Exception {
    var r =
        box.run(
            Scan.check(
                UP
                    + ";create table child(id int primary key, aid bigint references accounts(id),"
                    + " tag int unique)",
                "",
                DOWN));
    for (var k : List.of("PK child", "FK child", "INDEX child", "TABLE child"))
      assertTrue(r.diff().toString().contains(k), r.toString());
  }

  @Test
  void parallel() throws Exception {
    int count = 100;
    long start = System.nanoTime();
    try (var pool = Executors.newFixedThreadPool(5)) {
      var tasks = new ArrayList<Future<Sandbox.Result>>();
      for (int i = 0; i < count; i++) tasks.add(pool.submit(() -> box.run(ok())));
      for (var t : tasks) {
        var result = t.get(30, TimeUnit.SECONDS);
        assertEquals("PASS", result.outcome(), result.toString());
      }
    }
    System.out.printf(Locale.ROOT, "LOAD workers=5 passed=%d %.2f plans/s%n",
        count, count * 1e9 / (System.nanoTime() - start));
    assertReleased();
  }

  void assertReleased() throws Exception {
    var source = db.getDataSource().unwrap(HikariDataSource.class);
    assertEquals(0, source.getHikariPoolMXBean().getActiveConnections());
    try (var connection = source.getConnection()) {
      assertTrue(connection.getAutoCommit());
      assertFalse(connection.getSchema().matches("mg[0-9a-f]{32}"));
    }
    var schemas = db.queryForList("select schema_name from information_schema.schemata", String.class);
    assertFalse(schemas.stream().anyMatch(name -> name.matches("mg[0-9a-f]{32}")));
    if (!box.h2) {
      assertEquals("db_migration_guard_test", db.queryForObject("select current_database()", String.class));
      assertEquals(0, db.queryForObject(
          "select count(*) from pg_stat_activity where datname=current_database()"
              + " and pid<>pg_backend_pid() and state like 'idle in transaction%'", Integer.class));
    }
  }

  @Test
  void csrfRequired() throws Exception {
    web.perform(post("/api/reviews").with(user("a").roles("ADMIN")))
        .andExpect(status().isForbidden());
    web.perform(post("/api/reviews/1/APPROVED").with(user("a").roles("ADMIN")))
        .andExpect(status().isForbidden());
    web.perform(post("/api/reviews/1/REJECTED").with(user("dba").roles("DBA_REVIEWER"))
            .with(csrf().useInvalidToken()))
        .andExpect(status().isForbidden());
  }

  @Test
  void anonymousUsersMustSignIn() throws Exception {
    for (var path : List.of("/", "/api/session", "/api/reviews", "/api/reviews/1/report"))
      web.perform(get(path)).andExpect(status().is3xxRedirection())
          .andExpect(redirectedUrlPattern("**/login"));
  }

  @Test
  void sessionAndResponseHeaders() throws Exception {
    web.perform(get("/api/session").with(user("dev").roles("DEVELOPER")))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.role").value("ROLE_DEVELOPER"))
        .andExpect(jsonPath("$.csrf").isNotEmpty())
        .andExpect(header().string("X-Content-Type-Options", "nosniff"))
        .andExpect(header().string("Content-Security-Policy",
            org.hamcrest.Matchers.containsString("script-src 'self'")));
  }

  @ParameterizedTest
  @ValueSource(strings = {"0", "-1", "record.html", "1.csv", "word"})
  void reportRequiresPositiveNumericId(String value) throws Exception {
    web.perform(get("/api/reviews/{id}/report", value).with(user("dev")))
        .andExpect(status().isNotFound());
  }

  @Test
  void invalidInputIsNotPersisted() throws Exception {
    int count = db.queryForObject("select count(*) from reviews", Integer.class);
    for (var script : List.of(
        new Reviews.Script(" ", UP, SEED, DOWN),
        new Reviews.Script("x".repeat(101), UP, SEED, DOWN),
        new Reviews.Script("a\0b", UP, SEED, DOWN),
        new Reviews.Script("title", UP, null, DOWN),
        new Reviews.Script("title", null, "", DOWN),
        new Reviews.Script("title", UP, "", null),
        new Reviews.Script("title", UP, "", DOWN + "\0"),
        new Reviews.Script("title", UP, " ".repeat(6000), DOWN))) {
      web.perform(post("/api/reviews").with(user("dev").roles("DEVELOPER")).with(csrf())
              .contentType("application/json").content(json.writeValueAsBytes(script)))
          .andExpect(status().isBadRequest());
    }
    assertEquals(count, db.queryForObject("select count(*) from reviews", Integer.class));
  }

  @Test
  void reviewerCannotSubmit() throws Exception {
    web.perform(post("/api/reviews").with(user("b").roles("DBA_REVIEWER")).with(csrf()))
        .andExpect(status().isForbidden());
  }

  @Test
  void devCannotApprove() throws Exception {
    web.perform(post("/api/reviews/1/APPROVED").with(user("x").roles("DEVELOPER")).with(csrf()))
        .andExpect(status().isForbidden());
  }

  long submit(String up) throws Exception {
    var response = web.perform(
            post("/api/reviews")
                .with(user("dev").roles("DEVELOPER"))
                .with(csrf())
                .contentType("application/json")
                .content(
                    json.writeValueAsString(
                        new Reviews.Script("<script>alert(1)</script>", up, SEED, DOWN))))
        .andExpect(status().isOk())
        .andReturn().getResponse();
    return json.readTree(response.getContentAsByteArray()).required("id").longValue();
  }

  @Test
  void approval() throws Exception {
    long id = submit(UP);
    for (String u : List.of("dev", "dba", "other"))
      web.perform(
              post("/api/reviews/" + id + "/APPROVED").with(user(u).roles("ADMIN")).with(csrf()))
          .andExpect(status().is(u.equals("dba") ? 200 : 409));
    assertEquals("APPROVED",
        db.queryForObject("select state from reviews where id=?", String.class, id));
  }

  @Test
  void failedCannotApprove() throws Exception {
    web.perform(
            post("/api/reviews/" + submit("drop table accounts") + "/APPROVED")
                .with(user("dba").roles("DBA_REVIEWER"))
                .with(csrf()))
        .andExpect(status().isConflict());
  }

  @Test
  void rejectionIsFinalAndUnknownActionsDoNothing() throws Exception {
    long id = submit(UP);
    String path = "/api/reviews/" + id + "/";
    var reviewer = user("dba").roles("DBA_REVIEWER");
    web.perform(post(path + "PENDING").with(reviewer).with(csrf()))
        .andExpect(status().isBadRequest());
    web.perform(post(path + "REJECTED").with(reviewer).with(csrf()))
        .andExpect(status().isOk());
    web.perform(post(path + "APPROVED").with(reviewer).with(csrf()))
        .andExpect(status().isConflict());
    assertEquals("REJECTED",
        db.queryForObject("select state from reviews where id=?", String.class, id));
  }

  @Test
  void twoReviewersOnlyOneDecision() throws Exception {
    long id = submit(UP);
    var ready = new CyclicBarrier(2);
    try (var pool = Executors.newFixedThreadPool(2)) {
      List<Future<Integer>> requests = new ArrayList<>();
      for (var action : List.of("APPROVED", "REJECTED"))
        requests.add(pool.submit(() -> {
          ready.await(10, TimeUnit.SECONDS);
          return web.perform(post("/api/reviews/" + id + "/" + action)
                  .with(user("reviewer_" + action).roles("DBA_REVIEWER")).with(csrf()))
              .andReturn().getResponse().getStatus();
        }));
      List<Integer> status = new ArrayList<>();
      for (var request : requests) status.add(request.get(15, TimeUnit.SECONDS));
      Collections.sort(status);
      assertEquals(List.of(200, 409), status);
    }
    var state = db.queryForObject("select state from reviews where id=?", String.class, id);
    assertEquals("reviewer_" + state,
        db.queryForObject("select reviewer from reviews where id=?", String.class, id));
  }

  @Test
  void escape() throws Exception {
    long id = submit(UP + " /* </pre> & <b> */");
    var h =
        web.perform(get("/api/reviews/" + id + "/report").with(user("dev")))
            .andExpect(status().isOk())
            .andExpect(header().string("Content-Disposition", "attachment; filename=review-" + id + ".html"))
            .andReturn()
            .getResponse()
            .getContentAsString();
    assertTrue(
        h.contains("Content-Security-Policy")
            && h.contains("&lt;script&gt;")
            && h.contains("&lt;/pre&gt; &amp; &lt;b&gt;")
            && !h.contains("<script>"));
  }

  @Test
  void bench() throws Exception {
    for (int i = 0; i < 500; i++) ok();
    long start = System.nanoTime();
    int total = 0;
    for (int i = 0; i < 10000; i++) total += ok().issues().size();
    long ns = System.nanoTime() - start;
    assertEquals(10000, total);
    for (int i = 0; i < 3; i++) assertEquals("PASS", box.run(ok()).outcome());
    long[] times = new long[100];
    for (int i = 0; i < times.length; i++) {
      long t = System.nanoTime();
      assertEquals("PASS", box.run(ok()).outcome());
      times[i] = System.nanoTime() - t;
    }
    Arrays.sort(times);
    System.out.printf(
        Locale.ROOT,
        "BENCH %.1f plans/s p50 %.2f p95 %.2f ms%n",
        1e13 / ns,
        times[49] / 1e6,
        times[94] / 1e6);
    assertReleased();
  }
}
