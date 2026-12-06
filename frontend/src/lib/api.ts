import type { Attachment, RunState, Site, StreamHandlers } from "@/types";

/**
 * 后端统一响应信封。
 *
 * ```json
 * { "code": 0, "message": "ok", "data": {...}, "traceId": "abc123", "timestamp": "..." }
 * ```
 *
 * 只有 `code === 0` 是成功；真正要用的数据在 `data` 里。
 * SSE（`streamChat`）不走信封，事件流本身就是负载。
 */
export interface Envelope<T> {
  code: number;
  message?: string;
  data?: T;
  traceId?: string;
  timestamp?: string;
}

export class ApiError extends Error {
  /** HTTP 状态码 */
  status: number;
  /** 业务错误码（信封里的 code），例如 40004 */
  code?: number;
  /** 便于排查的服务端追踪 ID */
  traceId?: string;

  constructor(status: number, message: string, code?: number, traceId?: string) {
    super(message);
    this.name = "ApiError";
    this.status = status;
    this.code = code;
    this.traceId = traceId;
  }
}

let csrfToken: string | null = null;

async function ensureCsrf(): Promise<string> {
  if (csrfToken) return csrfToken;
  const res = await fetch("/api/auth/csrf", { credentials: "include" });
  const body = await readBody(res);
  if (!res.ok || !isEnvelope(body) || body.code !== 0) {
    throw new ApiError(res.status, messageOf(body, "无法建立安全会话"), codeOf(body), traceOf(body));
  }
  csrfToken = (body.data as { token?: string } | undefined)?.token ?? null;
  if (!csrfToken) throw new ApiError(res.status, "无法建立安全会话");
  return csrfToken;
}

export function clearCsrf() {
  csrfToken = null;
}

/** 解析响应体：先当 JSON 读，读不动就当纯文本兜底（如网关返回的 HTML 错误页） */
async function readBody(res: Response): Promise<unknown> {
  const text = await res.text().catch(() => "");
  if (!text) return undefined;
  try {
    return JSON.parse(text);
  } catch {
    return text;
  }
}

function isEnvelope(value: unknown): value is Envelope<unknown> {
  return typeof value === "object" && value !== null && "code" in (value as Record<string, unknown>);
}

function messageOf(body: unknown, fallback: string): string {
  if (isEnvelope(body) && typeof body.message === "string" && body.message) return body.message;
  if (typeof body === "string" && body.trim() && body.length < 200) return body.trim();
  return fallback;
}

function codeOf(body: unknown): number | undefined {
  return isEnvelope(body) && typeof body.code === "number" ? body.code : undefined;
}

function traceOf(body: unknown): string | undefined {
  return isEnvelope(body) && typeof body.traceId === "string" ? body.traceId : undefined;
}

/**
 * 发一个普通（非 SSE）请求，成功时返回信封里的 `data`。
 *
 * 失败时抛 {@link ApiError}，携带 HTTP 状态 + 信封里的 `message` / `code`。
 * 信封 `code !== 0` 但 HTTP 200 的极端情况也按失败处理。
 */
export async function api<T>(path: string, options: RequestInit = {}): Promise<T> {
  const method = (options.method ?? "GET").toUpperCase();
  const headers = new Headers(options.headers);
  if (options.body && !headers.has("Content-Type")) headers.set("Content-Type", "application/json");
  if (!["GET", "HEAD", "OPTIONS"].includes(method)) {
    headers.set("X-XSRF-TOKEN", await ensureCsrf());
  }

  const res = await fetch(path, { ...options, headers, credentials: "include" });
  const body = await readBody(res);

  if (!res.ok) {
    if (res.status === 401) clearCsrf();
    throw new ApiError(res.status, messageOf(body, "请求失败"), codeOf(body), traceOf(body));
  }

  // 204 / 空体：没有信封可拆
  if (res.status === 204 || body === undefined) return undefined as T;

  // 非信封响应（例如直接下发文件的预览接口）原样返回
  if (!isEnvelope(body)) return body as T;

  // 注意 code 可能是 0，必须用 !== 判断
  if (body.code !== 0) {
    if (res.status === 401) clearCsrf();
    throw new ApiError(res.status, messageOf(body, "请求失败"), body.code, body.traceId);
  }

  // DELETE 之类返回 {ok:true} / {deleted:true} 的也要落到 data 上
  return body.data as T;
}

/**
 * `GET /api/sessions/{id}/run`：这一轮跑到哪儿了（运行快照）。
 *
 * <p>何时调它：**只有"进来时发现已经在跑"这条路**（`onMounted` / 切换会话）。
 * 本页自己发起的运行走 SSE，事件直接到手上，不需要也不该再轮询 —— 两条路同时跑，
 * 同一段正文会被渲染两遍。
 *
 * <p>三种返回值：`running=true`（还在跑，用 `text` / `thinking` / `tools` 渲染现场）、
 * `running=false` + `startedAt`（刚跑完，重新拉会话）、
 * `running=false` + `startedAt===null`（从没跑过，正常加载）。
 * 会话不存在或不属于自己时抛 404 的 {@link ApiError}（后端不区分这两种情况）。
 */
export function fetchRunState(sessionId: string): Promise<RunState> {
  return api<RunState>(`/api/sessions/${sessionId}/run`);
}

/**
 * `POST /api/sessions/{id}/run/cancel`：请求停止正在跑的那一轮。
 *
 * <p>200 只代表**请求已送出**：服务端置取消标志 + 中断工作线程，harness 的整棵进程树
 * 由看门狗杀掉 —— 真正停下来要几秒。所以调用方必须接着轮询 {@link fetchRunState}
 * 直到 `running=false`，别在这里就当它已经停了。
 *
 * <p>没有在跑的任务时后端给 409（`40015 RUN_NOT_ACTIVE`）：那多半是这一轮刚好自己
 * 跑完了，按"已经停了"处理即可，不是失败。
 */
export function cancelRun(sessionId: string): Promise<{ ok: boolean; message: string }> {
  return api<{ ok: boolean; message: string }>(`/api/sessions/${sessionId}/run/cancel`, {
    method: "POST",
    body: "{}"
  });
}

/**
 * 发一条消息并消费 SSE 流。
 *
 * 事件名固定为 `status` / `tool` / `delta` / `thinking` / `usage` / `done` / `error`，
 * payload 不是信封。
 *
 * `thinking` 是模型的思考过程（Anthropic 的 thinking 块 / DeepSeek 的 reasoning_content），
 * payload 是 `{"text": "..."}`。它只用于展示，**不是正文**，不要拼进消息内容。
 *
 * `usage` 是**这一次模型调用**的 token 数，payload 是 `{"tokens": 12345}`。
 * agent 每循环一次推一条（多轮 harness 会推很多条），所以它同时是上下文占用的实时值。
 */
/**
 * `POST /api/sessions/{id}/attachments`：上传一张图片，拿到 `id`。
 *
 * <p>为什么是**先上传、后发送**两步：图片要落盘、要按文件头判真实格式、要算数量上限，
 * 这些都得在"这一轮开始跑"之前做完。用户点发送时只带一串 `attachmentIds`，
 * 服务端据此把它们绑定到刚从库里长出来的那条用户消息上。
 *
 * <p>**不要**手动设置 `Content-Type`：`multipart/form-data` 的 boundary 由浏览器生成，
 * 自己写死一个会把报文切坏。
 *
 * <p>失败原因由后端给（40019 会带上"这张图 9.2 MB，超过单张 8 MB 的上限"这类可执行文案），
 * 调用方原样展示即可，不要自己编一句"上传失败"。
 */
export function uploadAttachment(sessionId: string, file: File): Promise<Attachment> {
  return (async () => {
    const token = await ensureCsrf();
    const form = new FormData();
    // 字段名固定是 file（后端 @RequestParam("file")）
    form.append("file", file);
    const res = await fetch(`/api/sessions/${sessionId}/attachments`, {
      method: "POST",
      credentials: "include",
      headers: { "X-XSRF-TOKEN": token },
      body: form
    });
    const body = await readBody(res);
    if (!res.ok) {
      if (res.status === 401) clearCsrf();
      throw new ApiError(res.status, messageOf(body, "上传失败"), codeOf(body), traceOf(body));
    }
    if (!isEnvelope(body) || body.code !== 0) {
      throw new ApiError(res.status, messageOf(body, "上传失败"), codeOf(body), traceOf(body));
    }
    return body.data as Attachment;
  })();
}

export async function streamChat(
  sessionId: string,
  content: string,
  attachmentIds: string[] = [],
  handlers: StreamHandlers = {}
): Promise<void> {
  const token = await ensureCsrf();
  const payload: { content: string; attachmentIds?: string[] } = { content };
  // 空数组就不发这个字段：没有附件的请求体与加图片之前一字不差
  if (attachmentIds.length) payload.attachmentIds = attachmentIds;
  const res = await fetch(`/api/sessions/${sessionId}/messages`, {
    method: "POST",
    credentials: "include",
    headers: {
      "Content-Type": "application/json",
      Accept: "text/event-stream",
      "X-XSRF-TOKEN": token
    },
    body: JSON.stringify(payload)
  });
  if (!res.ok) {
    // 出错时后端返回的是普通 JSON 信封，不是事件流
    const body = await readBody(res);
    throw new ApiError(res.status, messageOf(body, "发送失败"), codeOf(body), traceOf(body));
  }
  if (!res.body) throw new ApiError(500, "浏览器不支持流式响应");

  const reader = res.body.getReader();
  const decoder = new TextDecoder();
  let buffer = "";
  let finished = false;

  while (!finished) {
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
      if (event === "status") handlers.onStatus?.(payload?.message ?? "");
      else if (event === "tool") handlers.onTool?.(payload);
      else if (event === "delta") handlers.onDelta?.(payload?.delta ?? "");
      else if (event === "thinking") handlers.onThinking?.(payload?.text ?? "");
      else if (event === "usage") {
        // 上下文占用的实时值：agent 每循环一次推一条，收到就刷新指示（不等会话重载）
        const tokens = Number(payload?.tokens ?? 0);
        if (Number.isFinite(tokens) && tokens > 0) handlers.onUsage?.(tokens);
      } else if (event === "done") {
        finished = true;
        handlers.onDone?.(payload?.site as Site | undefined, String(payload?.sessionId ?? sessionId));
      } else if (event === "error") {
        finished = true;
        // 后端的 message 是可读文案（例如额度用尽时的引导语），原样交给上层，
        // 不要在这里改写成「运行失败」之类的通用文案；没有 message 才回落到错误码
        const code = payload?.code as number | string | undefined;
        const message =
          typeof payload?.message === "string" && payload.message.trim()
            ? payload.message
            : typeof code === "string" && code.trim()
              ? code
              : "运行失败";
        handlers.onError?.(message, code);
      }
    }
  }
}
