const $ = (s) => document.querySelector(s),
  form = $("#submission"),
  dlg = $("dialog");
let session, rows, risks, speed;
const state = {
  FAILED: "未通过",
  PENDING: "待复核",
  APPROVED: "已批准",
  REJECTED: "已驳回",
};
const outcomes = {
  PASS: "结构一致",
  DRIFT: "结构残留",
  ERROR: "执行失败",
  BLOCKED: "静态拦截",
};
function example() {
  const fields = {
    title: "账户表新增城市字段",
    up: "ALTER TABLE accounts\nADD COLUMN city VARCHAR(30);",
    seed: "INSERT INTO accounts(id,email,city)\nVALUES (2,'test@example.org','杭州');\nSELECT COUNT(*) FROM accounts WHERE id=2;",
    down: "ALTER TABLE accounts DROP COLUMN city;",
  };
  for (const [k, v] of Object.entries(fields)) form.elements[k].value = v;
}
function el(parent, type, text, cls = "") {
  const node = document.createElement(type);
  node.textContent = text;
  node.className = cls;
  parent.append(node);
  return node;
}
async function api(path, data) {
  const res = await fetch(
    "/api/" + path,
    data
      ? {
          method: "POST",
          headers: {
            "Content-Type": "application/json",
            "X-CSRF-TOKEN": session.csrf,
          },
          body: JSON.stringify(data),
        }
      : {},
  );
  if (res.redirected) {
    location.replace("/login");
    throw Error("登录已过期，请重新登录");
  }
  if (!res.ok)
    throw Error(
      res.status === 409
        ? "评审状态已变更，请刷新"
        : "请求失败，请检查权限和输入长度",
    );
  const body = await res.text();
  return body ? JSON.parse(body) : null;
}
function show(r) {
  const c = $("#content"),
    a = $("#actions");
  c.replaceChildren();
  a.replaceChildren();
  const { script, issues, result } = r.review;
  el(c, "h2", "#" + r.id + " · " + script.title);
  el(
    c,
    "p",
    r.author +
      " 提交 · " +
      state[r.state] +
      (r.reviewer ? " · " + r.reviewer + " 复核" : ""),
  );
  el(c, "h3", outcomes[result.outcome] + " / " + result.ms + " ms");
  if (result.diff.length) el(c, "pre", result.diff.join("\n"));
  for (const i of issues)
    el(c, "p", i.level + " · " + i.file + " #" + i.number + "　" + i.hint);
  for (const k of ["up", "seed", "down"])
    el(c, "pre", k + ".sql\n" + script[k]);
  el(a, "a", "导出评审单").href = "/api/reviews/" + r.id + "/report";
  if (
    r.state === "PENDING" &&
    session.user !== r.author &&
    session.role !== "ROLE_DEVELOPER"
  ) {
    for (const action of ["APPROVED", "REJECTED"])
      el(a, "button", state[action].slice(1)).onclick = async () => {
        dlg.close();
        await api("reviews/" + r.id + "/" + action, {});
        await refresh();
      };
  }
  dlg.showModal();
}
async function refresh() {
  rows = await api("reviews");
  $("#history").replaceChildren();
  $("#count").textContent = "最近 " + rows.length + " 条";
  if (!rows.length)
    el($("#history"), "p", "暂无记录，提交变更后将在这里显示。");
  for (const r of rows) {
    const b = el($("#history"), "button", "", "entry");
    el(b, "b", "#" + r.id);
    const d = el(b, "div", r.review.script.title);
    el(
      d,
      "span",
      r.author +
        "　" +
        r.time.slice(5, 16) +
        "　" +
        outcomes[r.review.result.outcome],
    );
    el(b, "em", state[r.state], r.state);
    el(b, "span", "❯");
    b.onclick = () => show(r);
  }
  const issues = rows.flatMap((r) => r.review.issues);
  const data = ["BLOCKER", "WARNING", "INFO"].map((k, i) => ({
    name: ["阻断", "警告", "提示"][i],
    value: issues.filter((v) => v.level === k).length,
  }));
  risks.setOption({
    color: ["#e66765", "#f0ad42", "#17988b"],
    title: {
      text: String(issues.length),
      left: "25%",
      top: "39%",
      textAlign: "center",
    },
    legend: {
      orient: "vertical",
      right: "3%",
      top: "center",
      icon: "circle",
      formatter: (n) => n + "   " + data.find((d) => d.name === n).value,
    },
    series: [
      {
        type: "pie",
        center: ["27%", "50%"],
        radius: ["55%", "78%"],
        label: { show: false },
        stillShowZeroSum: false,
        data,
      },
    ],
  });
  const recent = rows
    .filter((r) => r.review.result.outcome !== "BLOCKED")
    .slice(0, 8)
    .reverse();
  speed.setOption({
    grid: { top: 12, left: 38, right: 8, bottom: 25 },
    xAxis: { type: "category", data: recent.map((r) => "#" + r.id) },
    yAxis: { type: "value", splitLine: { lineStyle: { color: "#eef2f5" } } },
    tooltip: { trigger: "axis" },
    series: [
      {
        type: "bar",
        barMaxWidth: 22,
        itemStyle: { color: "#15998a", borderRadius: [5, 5, 0, 0] },
        data: recent.map((r) => r.review.result.ms),
      },
    ],
  });
}
window.onunhandledrejection = (e) => {
  $("#notice").textContent = e.reason?.message || "请求失败，请刷新后重试";
};
async function init() {
  session = await api("session");
  $("#user").textContent =
    session.user +
    " · " +
    { ROLE_ADMIN: "管理员", ROLE_DEVELOPER: "开发", ROLE_DBA_REVIEWER: "复核" }[
      session.role
    ];
  $("input[type=hidden]").value = session.csrf;
  if (session.role === "ROLE_DBA_REVIEWER") {
    $("#editor").hidden = true;
    $(".layout").style.display = "block";
  }
  risks = echarts.init($("#risks"));
  speed = echarts.init($("#speed"));
  window.onresize = () => {
    risks.resize();
    speed.resize();
  };
  $("#refresh").onclick = refresh;
  $("#close").onclick = () => dlg.close();
  $("#example").onclick = example;
  example();
  form.onsubmit = async (e) => {
    e.preventDefault();
    const btn = $(".primary");
    btn.disabled = true;
    $("#notice").textContent = "";
    try {
      const created = await api("reviews", Object.fromEntries(new FormData(form)));
      await refresh();
      show(created);
    } finally {
      btn.disabled = false;
    }
  };
  await refresh();
}
init();

