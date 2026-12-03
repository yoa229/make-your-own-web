import { chromium } from "playwright-core";

const browser = await chromium.launch({
  executablePath: "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe",
  headless: true
});
const page = await browser.newPage({ viewport: { width: 1440, height: 1000 }, deviceScaleFactor: 1 });
page.on("console", (msg) => { if (msg.type() === "error") console.log("console", msg.text()); });
page.on("pageerror", (err) => console.log("pageerror", err.message));
await page.goto("http://127.0.0.1:5173/login", { waitUntil: "networkidle" });
await page.getByRole("button", { name: /用演示账号进入/ }).click();
await page.waitForURL("http://127.0.0.1:5173/");
await page.goto("http://127.0.0.1:5173/sites/site_e60f51a51816", { waitUntil: "networkidle" });
await page.waitForTimeout(1000);
console.log("detail", (await page.locator("body").innerText()).slice(0, 700));
await page.getByRole("button", { name: /^发布$/ }).click();
await page.waitForTimeout(1400);
console.log("after publish", (await page.locator("body").innerText()).slice(0, 500));
await page.screenshot({ path: "../.screenshots/site-detail.png", fullPage: true });
await browser.close();
