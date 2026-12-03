import { chromium } from "playwright-core";

const base = "http://127.0.0.1:8088";
const browser = await chromium.launch({
  executablePath: "C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe",
  headless: true
});
const page = await browser.newPage({ viewport: { width: 1440, height: 1000 }, deviceScaleFactor: 1 });
page.on("console", (msg) => { if (msg.type() === "error" && !msg.text().includes("401")) console.log("console", msg.text()); });
page.on("pageerror", (err) => console.log("pageerror", err.message));

await page.goto(base + "/login", { waitUntil: "networkidle" });
await page.screenshot({ path: "../.screenshots/final-login.png", fullPage: true });
await page.getByRole("button", { name: /用演示账号进入/ }).click();
await page.waitForURL(base + "/");
await page.waitForTimeout(800);
await page.screenshot({ path: "../.screenshots/final-dashboard.png", fullPage: true });
console.log("dashboard", (await page.locator("body").innerText()).slice(0, 260));

await page.goto(base + "/center", { waitUntil: "networkidle" });
await page.waitForTimeout(700);
await page.screenshot({ path: "../.screenshots/final-center.png", fullPage: true });

await page.goto(base + "/studio/s_mori", { waitUntil: "networkidle" });
await page.waitForTimeout(1000);
await page.screenshot({ path: "../.screenshots/final-studio.png", fullPage: false });

await page.goto(base + "/sites", { waitUntil: "networkidle" });
await page.waitForTimeout(500);
await page.screenshot({ path: "../.screenshots/final-sites.png", fullPage: true });

await page.goto(base + "/agents", { waitUntil: "networkidle" });
await page.waitForTimeout(400);
await page.screenshot({ path: "../.screenshots/final-agents.png", fullPage: true });

await page.goto(base + "/settings", { waitUntil: "networkidle" });
await page.waitForTimeout(400);
await page.screenshot({ path: "../.screenshots/final-settings.png", fullPage: true });

await page.goto(base + "/admin", { waitUntil: "networkidle" });
await page.waitForTimeout(500);
await page.screenshot({ path: "../.screenshots/final-admin.png", fullPage: true });

const mobile = await browser.newPage({ viewport: { width: 390, height: 844 }, deviceScaleFactor: 1 });
await mobile.goto(base + "/", { waitUntil: "networkidle" });
await mobile.waitForTimeout(500);
await mobile.screenshot({ path: "../.screenshots/final-mobile.png", fullPage: true });

console.log("final url", page.url());
await browser.close();
