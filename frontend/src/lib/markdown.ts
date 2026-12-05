/**
 * 极小的 Markdown 渲染器 —— 只做 AI 回复里真用得上的那十来种语法。
 *
 * <p>为什么自己写：整站<b>不新增依赖</b>（`package.json` 一行都不动），
 * 所以 `marked` / `markdown-it` / `DOMPurify` 都不能用。
 *
 * <p>支持：标题（`#`~`######`）、`**加粗**`、`*斜体*`、`` `行内代码` ``、
 * ``` 围栏代码块 ```、无序列表、有序列表、引用、分隔线、`[文字](url)`、
 * 空行分段、单个换行。
 *
 * <h3>安全模型（改这个文件之前先把这段读完）</h3>
 *
 * <ol>
 *   <li><b>先 HTML 转义，再做 Markdown 替换</b>。顺序反了就是 XSS：
 *       先替换的话，模型吐出来的 `&lt;img src=x onerror=…&gt;` 会原样带着标签进 DOM。
 *       转义之后正文里已经<b>不可能</b>再有 `<`，所以最终 HTML 里的每一个标签
 *       都只可能来自本文件的模板字符串。</li>
 *   <li>转义覆盖 `&amp; &lt; &gt; " '` 这五个 —— 它们是能改变 DOM 结构的全部入口。</li>
 *   <li>链接协议只放行 `http:` / `https:` / `mailto:`，一律带
 *       `rel="noopener noreferrer"` + `target="_blank"`；
 *       协议不放行（例如 `javascript:`）时退化成纯文字，<b>不给可点入口</b>。</li>
 *   <li>占位符用 `\u0000 &lt;下标&gt; \u0000`：这个字符在入口处就被从原文里删干净了，
 *       所以模型输出<b>伪造不出</b>占位符 —— 没有它，`v-html` 就等于把原文交出去了。</li>
 * </ol>
 *
 * <p>唯一的调用方是 `components/RunBlocks.vue` 的 `v-html`。
 * **不要**把任何没走过 {@link renderMarkdown} 的字符串塞进 `v-html`。
 */

/** 五个能改变 DOM 结构的字符，全部转成实体 */
const ESCAPES: Readonly<Record<string, string>> = {
  "&": "&amp;",
  "<": "&lt;",
  ">": "&gt;",
  '"': "&quot;",
  "'": "&#39;"
};

/** 占位符边界符：入口处会被从原文删掉，所以原文伪造不出来（见文件头第 4 条） */
const SLOT = "\u0000";

/** 还原占位符用；链接的 label 里可能还嵌着一层，所以外层要循环还原 */
const RE_SLOT = /\u0000(\d+)\u0000/g;

/** 引用嵌套封顶：`>>>>>>>>>>…` 这种输入不能让递归把函数栈打穿 */
const MAX_DEPTH = 5;

const RE_BLANK = /^\s*$/;
const RE_FENCE = /^\s*(`{3,}|~{3,})(.*)$/;
const RE_HEADING = /^(#{1,6})\s+(.*?)\s*$/;
const RE_HR = /^\s*(?:-{3,}|\*{3,}|_{3,})\s*$/;
/*
 * 引用认的是 `&gt;` 而不是 `>`：块级解析跑在**转义之后**（这是安全模型的要求），
 * 原文的 `>` 到这里已经是 `&gt;` 了。所以这些正则<b>不能照抄 CommonMark</b> ——
 * 凡是涉及到 `& < > " '` 的语法符号，都要按转义形态来写。
 */
const RE_QUOTE = /^\s*&gt;\s?(.*)$/;
const RE_UL = /^\s*[-*+]\s+(.*)$/;
const RE_OL = /^\s*\d+[.)]\s+(.*)$/;
const RE_CODE_SPAN = /`([^`]+)`/g;
const RE_LINK = /\[([^\]]*)\]\(([^()\s]+)\)/g;
const RE_BOLD = /\*\*([^*]+?)\*\*/g;
const RE_ITALIC = /\*([^\s*][^*\n]*?)\*/g;

/**
 * HTML 转义。**必须在任何 Markdown 替换之前调用**。
 *
 * <p>单独导出是为了让安全自测能直接断言这一步，而不是隔着渲染器猜。
 */
export function escapeHtml(text: string): string {
  return text.replace(/[&<>"']/g, (ch) => ESCAPES[ch] ?? ch);
}

/**
 * 把一段 Markdown 渲染成**可以直接放进 `v-html`** 的 HTML。
 *
 * <p>三步，顺序不能换：规范化换行并抹掉占位符边界符 → {@link escapeHtml} →
 * 按块 / 行内两级做 Markdown 替换。
 *
 * <p>它是<b>纯函数</b>：同样的输入永远得到同样的输出，不读写任何外部状态，
 * 所以流式输出时每来一个 `delta` 全量重算一遍也不会出错（半截的 ``` 围栏
 * 就按"还没收尾"处理，正文照常显示）。
 */
export function renderMarkdown(text: string): string {
  if (!text) return "";
  const source = text
    // 统一换行：`\r\n` 留着会让标题、列表末尾多一个看不见的字符
    .replace(/\r\n?/g, "\n")
    // 先把占位符边界符删干净：之后只有本文件能造出占位符
    .replace(/\u0000/g, "");
  return renderBlocks(escapeHtml(source).split("\n"));
}

// ---------------------------------------------------------------- 块级

/** 一行是不是块级语法的开头（段落遇到它就收尾） */
function startsBlock(line: string): boolean {
  if (RE_BLANK.test(line) || RE_FENCE.test(line) || RE_HR.test(line)) return true;
  if (RE_QUOTE.test(line) || RE_UL.test(line) || RE_OL.test(line)) return true;
  const heading = RE_HEADING.exec(line);
  return !!heading && !!heading[2];
}

/** 收尾围栏：整行只有三个以上的反引号 / 波浪号，且和开启的那个同类 */
function isFenceEnd(line: string, marker: string): boolean {
  const trimmed = line.trim();
  if (trimmed.length < 3) return false;
  return trimmed[0] === marker[0] && /^(`+|~+)$/.test(trimmed);
}

/**
 * 行级解析：把一段已经转义过的文本切成块。
 *
 * <p>`depth` 只用于引用嵌套（引用里还能套列表、代码块）。
 */
function renderBlocks(lines: string[], depth = 0): string {
  const out: string[] = [];
  let i = 0;

  while (i < lines.length) {
    const line = lines[i];

    if (RE_BLANK.test(line)) {
      i += 1;
      continue;
    }

    // 围栏代码块：内部<b>不做任何 Markdown 替换</b>，换行与缩进原样保留
    const fence = RE_FENCE.exec(line);
    if (fence) {
      const marker = fence[1];
      const body: string[] = [];
      i += 1;
      while (i < lines.length && !isFenceEnd(lines[i], marker)) {
        body.push(lines[i]);
        i += 1;
      }
      // 有收尾围栏就吃掉它；流式中途没有收尾，也照样把已经收到的内容渲染出来
      if (i < lines.length) i += 1;
      out.push(`<pre><code>${body.join("\n")}</code></pre>`);
      continue;
    }

    if (RE_HR.test(line)) {
      out.push("<hr />");
      i += 1;
      continue;
    }

    const heading = RE_HEADING.exec(line);
    if (heading && heading[2]) {
      // 对话里的正文：`#` 只给到 h4 —— 再往上就比对话标题还大了
      const level = Math.min(6, heading[1].length + 3);
      out.push(`<h${level}>${inline(heading[2])}</h${level}>`);
      i += 1;
      continue;
    }

    if (RE_QUOTE.test(line)) {
      const quoted: string[] = [];
      let item = RE_QUOTE.exec(lines[i]);
      while (item) {
        quoted.push(item[1]);
        i += 1;
        item = i < lines.length ? RE_QUOTE.exec(lines[i]) : null;
      }
      const inner = depth < MAX_DEPTH
        ? renderBlocks(quoted, depth + 1)
        : inline(quoted.join(" "));
      out.push(`<blockquote>${inner}</blockquote>`);
      continue;
    }

    if (RE_UL.test(line) || RE_OL.test(line)) {
      const re = RE_UL.test(line) ? RE_UL : RE_OL;
      const tag = re === RE_UL ? "ul" : "ol";
      const items: string[] = [];
      let item = re.exec(lines[i]);
      while (item) {
        items.push(item[1]);
        i += 1;
        item = i < lines.length ? re.exec(lines[i]) : null;
      }
      out.push(`<${tag}>${items.map((t) => `<li>${inline(t)}</li>`).join("")}</${tag}>`);
      continue;
    }

    // 剩下的都是段落：连续行合成一个 <p>，行与行之间是 <br />
    const para: string[] = [];
    while (i < lines.length && !startsBlock(lines[i])) {
      para.push(lines[i]);
      i += 1;
    }
    if (para.length) {
      out.push(`<p>${para.map((l) => inline(l)).join("<br />")}</p>`);
    } else {
      // 保险：认不出的行也要往前走，绝不允许死循环
      i += 1;
    }
  }

  // 块之间用换行分隔：`v-html` 塞进去之后在开发者工具里还能一行一行看
  // （`.md-body` 是正常 white-space，这些换行不影响显示）
  return out.join("\n");
}

// ---------------------------------------------------------------- 行内

/**
 * 链接协议白名单。
 *
 * <p>先抹掉空白与控制字符再判断（`java\tscript:` 这类写法骗不过朴素的前缀判断），
 * 然后<b>只认这三种协议</b>：`http:` / `https:` / `mailto:`。
 * 相对路径也一并拒绝 —— 对话里的链接要么是外链要么是邮件，没有第三种。
 *
 * @returns 放行时返回可直接进 `href` 的字符串，否则返回 `null`（调用方退化成纯文字）
 */
function safeHref(raw: string): string | null {
  const url = raw.replace(/[\u0000-\u0020\u007f]+/g, "");
  const scheme = /^([a-z][a-z0-9+.-]*):/i.exec(url);
  if (!scheme) return null;
  const name = scheme[1].toLowerCase();
  return name === "http" || name === "https" || name === "mailto" ? url : null;
}

/** 加粗 + 斜体（链接 label 里也要跑一遍，所以单独抽出来） */
function emphasis(text: string): string {
  // 加粗必须在斜体之前：`**` 先被吃掉，后面的斜体规则才不会把它撕成两半
  return text
    .replace(RE_BOLD, "<strong>$1</strong>")
    .replace(RE_ITALIC, "<em>$1</em>");
}

/**
 * 行内解析。
 *
 * <p>顺序是刻意的：先把行内代码和链接<b>摘成占位符</b>，再跑加粗/斜体，
 * 最后还原占位符。这样 URL 里的 `*` 不会被斜体规则啃掉、`<code>` 里的内容
 * 也不会被二次加工。
 *
 * <p>注意：这里的 `text` 已经是**转义过的**（`<` 全是 `&lt;`），
 * 所以拼进去的每一段原文都天然安全。
 */
function inline(text: string): string {
  const slots: string[] = [];
  const keep = (html: string): string => `${SLOT}${slots.push(html) - 1}${SLOT}`;

  // 1. 行内代码：内容已经转义过，原样放进 <code>
  let rest = text.replace(RE_CODE_SPAN, (_whole, code: string) => keep(`<code>${code}</code>`));

  // 2. 链接。协议不放行时只留 label —— 不给可点的入口，也不丢掉用户本来要看的字
  rest = rest.replace(RE_LINK, (_whole, label: string, url: string) => {
    const href = safeHref(url);
    if (!href) return label;
    return keep(
      `<a href="${href}" target="_blank" rel="noopener noreferrer">${emphasis(label)}</a>`
    );
  });

  // 3. 加粗 / 斜体
  rest = emphasis(rest);

  // 4. 还原占位符。链接 label 里可能嵌着行内代码的占位符，所以要还原到没有为止
  for (let guard = 0; guard < 8 && rest.includes(SLOT); guard += 1) {
    rest = rest.replace(RE_SLOT, (_whole, index: string) => slots[Number(index)] ?? "");
  }

  return rest;
}
