package guard;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.SQLException;
import java.util.*;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.HtmlUtils;

@RestController
@RequestMapping("/api")
class Reviews {
  final Sandbox box;
  final JdbcTemplate jdbc;
  final ObjectMapper json;

  Reviews(Sandbox box, JdbcTemplate jdbc, ObjectMapper json) {
    this.box = box;
    this.jdbc = jdbc;
    this.json = json;
  }

  record Script(String title, String up, String seed, String down) {}

  record Review(Script script, List<Scan.Issue> issues, Sandbox.Result result) {}

  // PostgreSQL text cannot store NUL. Reject malformed UTF-16 on both backends.
  static boolean invalidText(String value, int limit) {
    return value == null || value.length() > limit || value.indexOf('\0') >= 0
        || !java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(value);
  }

  @GetMapping("/session")
  Map<String, String> session(Authentication a, CsrfToken token) {
    return Map.of(
        "user",
        a.getName(),
        "csrf",
        token.getToken(),
        "role",
        a.getAuthorities().iterator().next().getAuthority());
  }

  @PostMapping("/reviews")
  Row submit(@RequestBody Script input, Authentication a) throws Exception {
    if (invalidText(input.title, 100)
        || input.title.isBlank()
        || invalidText(input.up, Scan.MAX_SCRIPT)
        || invalidText(input.seed, Scan.MAX_SCRIPT)
        || invalidText(input.down, Scan.MAX_SCRIPT)
        || input.up.length() + input.seed.length() + input.down.length() > Scan.MAX_SCRIPT)
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
    var plan = Scan.check(input.up, input.seed, input.down);
    var review = new Review(input, plan.issues(), box.run(plan));

    var key = new org.springframework.jdbc.support.GeneratedKeyHolder();
    String payload = json.writeValueAsString(review);
    jdbc.update(
        c -> {
          var st =
              c.prepareStatement(
                  "insert into reviews(title,author,payload,state) values(?,?,?,?)",
                  new String[] {"id"});
          st.setString(1, input.title);
          st.setString(2, a.getName());
          st.setString(3, payload);
          st.setString(4, review.result.outcome().equals("PASS") ? "PENDING" : "FAILED");
          return st;
        },
        key);
    return jdbc.queryForObject(
        "select * from reviews where id=?", this::map, key.getKey().longValue());
  }

  record Row(long id, String author, String state, String reviewer, String time, Review review) {}

  Row map(java.sql.ResultSet rs, int i) throws SQLException {
    try {
      return new Row(
          rs.getLong("id"),
          rs.getString("author"),
          rs.getString("state"),
          rs.getString("reviewer"),
          rs.getString("created_at"),
          json.readValue(rs.getString("payload"), Review.class));
    } catch (java.io.IOException e) {
      throw new SQLException(e);
    }
  }

  @GetMapping("/reviews")
  List<Row> list() {
    return jdbc.query("select * from reviews order by id desc limit 50", this::map);
  }

  @PostMapping("/reviews/{id:[1-9][0-9]*}/{action}")
  void decide(@PathVariable long id, @PathVariable String action, Authentication a) {
    if (!Set.of("APPROVED", "REJECTED").contains(action))
      throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
    if (jdbc.update(
            "update reviews set state=?, reviewer=? where id=? and state='PENDING' and author<>?",
            action,
            a.getName(),
            id,
            a.getName())
        != 1) throw new ResponseStatusException(HttpStatus.CONFLICT);
  }

  static String esc(Object s) {
    return HtmlUtils.htmlEscape(Objects.toString(s, "—"), "UTF-8");
  }

  @GetMapping(value = "/reviews/{id:[1-9][0-9]*}/report", produces = "text/html;charset=UTF-8")
  ResponseEntity<String> report(@PathVariable long id) {
    var row =
        jdbc.query("select * from reviews where id=?", this::map, id).stream()
            .findFirst()
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    var r = row.review;
    var q = r.script;
    var h =
        new StringBuilder(
            """
<!doctype html><html lang="zh-CN"><meta charset="utf-8">
<meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'">
<meta name="viewport" content="width=device-width, initial-scale=1"><title>数据库变更发布评审单</title>
<style>body{margin:5% auto;padding:0 5%;max-width:840px;font:16px/1.8 sans-serif;color:#14344a;overflow-wrap:anywhere}h1{font-size:24px;border-bottom:3px solid teal}pre{white-space:pre-wrap;background:#eef5f6;padding:15px}h3{break-after:avoid}</style>
<h1>数据库变更发布评审单</h1>
""");
    h.append(
        "<h2>#"
            + id
            + " · "
            + esc(q.title)
            + "</h2><p>"
            + esc(row.time)
            + " · 提交 "
            + esc(row.author)
            + " · 复核 "
            + esc(row.reviewer)
            + " · "
            + esc(row.state)
            + "</p>");
    h.append(
        "<h3>沙盒演练 · "
            + esc(r.result.outcome())
            + " / "
            + r.result.ms()
            + " ms</h3><pre>"
            + esc(String.join("\n", r.result.diff()))
            + "</pre><h3>风险明细（"
            + r.issues.size()
            + "）</h3>");
    for (var i : r.issues)
      h.append(
          "<p>"
              + esc(i.level())
              + " · "
              + esc(i.file())
              + " #"
              + i.number()
              + " · "
              + esc(i.hint())
              + "</p>");
    h.append(
        "<h3>变更 SQL</h3><pre>"
            + esc(q.up)
            + "</pre><h3>样本校验</h3><pre>"
            + esc(q.seed)
            + "</pre><h3>回滚 SQL</h3><pre>"
            + esc(q.down)
            + "</pre></html>");
    return ResponseEntity.ok()
        .header("Content-Disposition", "attachment; filename=review-" + id + ".html")
        .body(h.toString());
  }
}
