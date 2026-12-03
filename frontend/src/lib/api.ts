import type { StreamHandlers } from "@/types";

export class ApiError extends Error {
  status: number;
  code?: string;
  constructor(status: number, message: string, code?: string) {
    super(message);
    this.status = status;
    this.code = code;
  }
}

let csrfToken: string | null = null;

async function ensureCsrf(): Promise<string> {
  if (csrfToken) return csrfToken;
  const res = await fetch("/api/auth/csrf", { credentials: "include" });
  if (!res.ok) throw new ApiError(res.status, "无法建立安全会话");
  const data = (await res.json()) as { token: string };
  csrfToken = data.token;
  return csrfToken;
}

export function clearCsrf() {
  csrfToken = null;
}

export async function api<T>(path: string, options: RequestInit = {}): Promise<T> {
  const method = (options.method ?? "GET").toUpperCase();
  const headers = new Headers(options.headers);
  if (options.body && !headers.has("Content-Type")) headers.set("Content-Type", "application/json");
  if (!["GET", "HEAD", "OPTIONS"].includes(method)) {
    headers.set("X-XSRF-TOKEN", await ensureCsrf());
  }
  const res = await fetch(path, {
    ...options,
    headers,
    credentials: "include"
  });
  if (!res.ok) {
    let message = "请求失败";
    let code: string | undefined;
    try {
      const body = await res.json();
      message = body?.error?.message ?? message;
      code = body?.error?.code;
    } catch {
      // ignore
    }
    if (res.status === 401) clearCsrf();
    throw new ApiError(res.status, message, code);
  }
  if (res.status === 204) return undefined as T;
  const text = await res.text();
  return (text ? JSON.parse(text) : undefined) as T;
}

export async function streamChat(
  sessionId: string,
  content: string,
  handlers: StreamHandlers = {}
): Promise<void> {
  const token = await ensureCsrf();
  const res = await fetch(`/api/sessions/${sessionId}/messages`, {
    method: "POST",
    credentials: "include",
    headers: {
      "Content-Type": "application/json",
      Accept: "text/event-stream",
      "X-XSRF-TOKEN": token
    },
    body: JSON.stringify({ content })
  });
  if (!res.ok) {
    let message = "发送失败";
    try {
      const body = await res.json();
      message = body?.error?.message ?? message;
    } catch {}
    throw new ApiError(res.status, message);
  }
  if (!res.body) throw new ApiError(500, "浏览器不支持流式响应");

  const reader = res.body.getReader();
  const decoder = new TextDecoder();
  let buffer = "";
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true }).replace(/\r\n/g, "\n");
    let idx: number;
    while ((idx = buffer.indexOf("\n\n")) >= 0) {
      const block = buffer.slice(0, idx);
      buffer = buffer.slice(idx + 2);
      if (!block.trim()) continue;
      let event = "message";
      const dataLines: string[] = [];
      for (const line of block.split("\n")) {
        if (line.startsWith("event:")) event = line.slice(6).trim();
        else if (line.startsWith("data:")) dataLines.push(line.slice(5).trim());
      }
      if (!dataLines.length) continue;
      const raw = dataLines.join("\n");
      let payload: any;
      try {
        payload = JSON.parse(raw);
      } catch {
        payload = raw;
      }
      if (event === "status") handlers.onStatus?.(payload.message ?? "");
      else if (event === "tool") handlers.onTool?.(payload);
      else if (event === "delta") handlers.onDelta?.(payload.delta ?? "");
      else if (event === "done") handlers.onDone?.(payload.site);
      else if (event === "error") handlers.onError?.(payload.message ?? "运行失败");
    }
  }
}

export async function resolvePublicSites(): Promise<{ sites: any[]; stats: any }> {
  return api("/api/public/center");
}
