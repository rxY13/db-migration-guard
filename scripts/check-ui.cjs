// Run from the repository root after mvn verify. Only the disposable child JVM is used.
const { chromium } = require("playwright-core");
const { spawn } = require("node:child_process");
const { createInterface } = require("node:readline");
const assert = require("node:assert/strict");
const fs = require("node:fs/promises");

function start(app) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(Error("启动超时")), 30000);
    const lines = createInterface({ input: app.stdout });
    lines.on("line", (line) => {
      const match = line.match(/Tomcat started on port (\d+)/);
      if (match) {
        clearTimeout(timer);
        resolve("http://127.0.0.1:" + match[1]);
      }
    });
    app.once("error", reject);
    app.once("exit", (code) => {
      clearTimeout(timer);
      reject(Error("演示实例退出，返回码 " + code));
    });
  });
}

async function check(browser, url) {
  const errors = [];
  async function login(user, width, height) {
    const page = await browser.newPage({
      viewport: { width, height },
      deviceScaleFactor: 2,
      isMobile: width < 500,
      hasTouch: width < 500,
    });
    page.setDefaultTimeout(8000);
    page.on("pageerror", (error) => errors.push(error.message));
    page.on("console", (msg) => {
      if (msg.type() === "error") errors.push(msg.text());
    });
    await page.goto(url);
    await page.fill("[name=username]", user);
    await page.fill("[name=password]", user + "-demo");
    await page.click("button");
    await page.waitForSelector("#risks canvas");
    return page;
  }

  const desktop = await login("developer", 1360, 920);
  async function submit(title, up, down, expected) {
    await desktop.click("#example");
    if (up) {
      await desktop.fill("[name=title]", title);
      await desktop.fill("[name=up]", up);
      await desktop.fill("[name=seed]", "");
      await desktop.fill("[name=down]", down);
    }
    await desktop.click(".primary");
    const heading = await desktop.innerText("dialog[open] h3");
    assert.ok(heading.startsWith(expected), heading);
    await desktop.click("#close");
  }

  await submit("", "", "", "结构一致");
  const dba = await login("dba", 1360, 920);
  assert.equal(await dba.isVisible("#editor"), false);
  await dba.locator(".entry").first().click();
  await dba.getByText("批准", { exact: true }).click();
  await dba.waitForSelector(".APPROVED");
  await dba.locator(".entry").first().click();
  const download = dba.waitForEvent("download");
  await dba.click("#actions a");
  const report = await download;
  assert.equal(report.suggestedFilename(), "review-1.html");
  const html = await fs.readFile(await report.path(), "utf8");
  assert.ok(html.includes("APPROVED") && html.includes("Content-Security-Policy"));

  await submit("清理过期账户", "delete from accounts", "drop table temp", "静态拦截");
  await submit("订单表增加账户外键",
    "create table orders(id int primary key, aid bigint references accounts(id))",
    "drop table orders", "结构一致");
  await submit("账户邮箱索引调整",
    "create index ix_mail on accounts(email);alter table accounts add flag int",
    "alter table accounts drop column flag", "结构残留");
  await submit("账户启用状态标记", "alter table accounts add active boolean default true",
    "alter table accounts drop column active", "结构一致");
  await submit("审计记录时间戳", "create table events(id bigint primary key, logged timestamp)",
    "drop table events", "结构一致");
  await desktop.click("#example");
  const mobile = await login("developer", 390, 844);
  const shots = [];
  for (const [name, page] of [["desktop", desktop], ["mobile", mobile]]) {
    await page.waitForSelector(".APPROVED");
    assert.equal(await page.locator(".entry").count(), 6);
    assert.ok(await page.locator("#history").evaluate((list) => list.scrollHeight <= list.clientHeight));
    assert.equal(await page.locator(".FAILED").count(), 2);
    assert.equal(await page.locator(".charts canvas").count(), 2);
    assert.equal(await page.innerText("#notice"), "");
    await page.waitForTimeout(1200); // Wait for chart animations to finish.
    const width = await page.evaluate(() => document.documentElement.scrollWidth);
    assert.equal(width, page.viewportSize().width);
    shots.push([name, await page.screenshot({ fullPage: true })]);
    console.log(name, width, "px");
  }
  await mobile.locator(".entry").first().click();
  assert.ok((await mobile.innerText("dialog[open] h2")).includes("审计记录时间戳"));
  await mobile.click("#close");
  assert.deepEqual(errors, []);
  for (const [name, image] of shots) await fs.writeFile("docs/images/" + name + ".png", image);
  console.log("Chrome", browser.version(), "6 submissions, approval, report, 0 console/page errors");
}

async function main() {
  const app = spawn("java", [
    "-jar", "target/db-migration-guard-1.0.0.jar", "--server.port=0", "--server.address=127.0.0.1",
    "--spring.datasource.url=jdbc:h2:mem:ui;DATABASE_TO_LOWER=TRUE", "--spring.datasource.username=sa",
    "--spring.datasource.password=",
  ], {
    windowsHide: true,
    stdio: ["ignore", "pipe", "inherit"],
    env: { ...process.env, GUARD_DEVELOPER: "developer-demo", GUARD_DBA_REVIEWER: "dba-demo" },
  });
  let browser;
  try {
    const url = await start(app);
    browser = await chromium.launch({ channel: "chrome", headless: true, timeout: 15000 });
    await check(browser, url);
  } finally {
    app.kill();
    if (browser) await browser.close();
  }
}

main().catch((error) => {
  console.error(error);
  process.exitCode = 1;
});
