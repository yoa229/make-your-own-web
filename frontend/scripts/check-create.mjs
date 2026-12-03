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
await page.locator(".hero-composer button.btn.primary").click();
await page.waitForTimeout(500);
await page.locator('.create-modal input[placeholder*="森野花房"]').fill("白噪音书房");
await page.locator('.create-modal textarea').fill("一间可以通宵读书的自习室，白噪音、旧木桌、只开一盏灯。");
await page.getByRole("button", { name: /下一步/ }).click();
await page.waitForTimeout(400);
console.log("step2", (await page.locator(".create-modal").innerText()).slice(0, 200));
await page.locator(".create-modal .modal-actions .btn.primary").click();
await page.waitForTimeout(1200);
await page.getByRole("button", { name: /进入铸造台/ }).click();
await page.waitForURL(/\/studio\//, { timeout: 30000 });
console.log("studio url", page.url());
await page.waitForTimeout(12000);
console.log("studio text", (await page.locator("body").innerText()).slice(-900));
await page.screenshot({ path: "../.screenshots/studio-created.png", fullPage: false });
const sessionId = page.url().split("/studio/")[1];
console.log("sessionId", sessionId);
await browser.close();
