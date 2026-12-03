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
await page.goto("http://127.0.0.1:5173/studio/s_mori", { waitUntil: "networkidle" });
await page.waitForTimeout(1500);
console.log("url", page.url());
console.log("studio", (await page.locator("body").innerText()).slice(0, 900));
await page.screenshot({ path: "../.screenshots/studio.png", fullPage: false });
await page.goto("http://127.0.0.1:5173/center", { waitUntil: "networkidle" });
await page.waitForTimeout(800);
await page.screenshot({ path: "../.screenshots/center.png", fullPage: true });
await browser.close();
