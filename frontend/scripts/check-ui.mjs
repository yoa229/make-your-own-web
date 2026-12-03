import { chromium } from "playwright-core";

const browser = await chromium.launch({
  executablePath: "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe",
  headless: true
});
const page = await browser.newPage({ viewport: { width: 1440, height: 1000 }, deviceScaleFactor: 1 });
page.on("console", (msg) => console.log("console", msg.type(), msg.text()));
page.on("pageerror", (err) => console.log("pageerror", err.stack || err.message));
page.on("requestfailed", (req) => console.log("requestfailed", req.url(), req.failure()?.errorText));
await page.goto("http://127.0.0.1:5173/", { waitUntil: "networkidle", timeout: 30000 });
console.log("title", await page.title());
console.log("body", (await page.locator("body").innerText()).slice(0, 500));
await page.screenshot({ path: "../.screenshots/landing2.png", fullPage: true });
await browser.close();
