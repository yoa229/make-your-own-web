import type { PageResult } from "@/types";

/**
 * 分页状态与请求串的<b>唯一</b>拼装处。
 *
 * <p>后端所有列表接口共用一套形状 {@link PageResult}（`items/total/page/size/pages`），
 * 页码 0 基、`size` 默认 20 上限 100、越界自动夹紧。所以前端只需要三件事：
 * <ol>
 *   <li>每张列表各自持有一份 {@link PagingState}（<b>不要共用同一个 page</b>：
 *       翻审计日志不该把用户表也翻过去）；</li>
 *   <li>发请求时用 {@link pageQuery} 拼 `?page=&size=`（外加可选的筛选参数）；</li>
 *   <li>拿到响应后交给 {@link adoptPage} —— 以<b>后端</b>回的分页元信息为准，
 *       因为 `size` 可能被夹紧、`page` 也可能超出范围。</li>
 * </ol>
 *
 * <p>写操作（审核 / 删除 / 暂停…）之后要重拉<b>当前页</b>，用 {@link reloadPage}：
 * 它会处理"这一页被删空了"的情况 —— 回退一页，而不是把用户晾在空白页上。
 */

/** 一次分页请求需要的最小信息（拼查询串只要这两个） */
export interface PageRequest {
  /** 0 基页码 */
  page: number;
  /** 页大小 */
  size: number;
}

/** 一张列表的分页状态：{@link PageRequest} + 后端回的总数 / 总页数 */
export interface PagingState extends PageRequest {
  /** 过滤后的总行数（不是本页行数） */
  total: number;
  /** 总页数 = ceil(total/size)；total === 0 时是 0 */
  pages: number;
}

/** 新建一份分页状态：第 0 页、指定页大小、还不知道总数 */
export function pagingState(size: number): PagingState {
  return { page: 0, size, total: 0, pages: 0 };
}

/**
 * 拼查询串：`?page=0&size=10&category=数字艺术`。
 *
 * <p>`extra` 里值为 `null` / `undefined` / 空字符串的键会被<b>整个省掉</b> ——
 * "不筛"就是不带这个参数，不要拼成 `category=`（后端会把它当成一个空分类去匹配）。
 */
export function pageQuery(
  request: PageRequest,
  extra?: Record<string, string | null | undefined>
): string {
  const params = new URLSearchParams({ page: String(request.page), size: String(request.size) });
  for (const [key, value] of Object.entries(extra ?? {})) {
    if (value != null && value !== "") params.set(key, value);
  }
  return `?${params.toString()}`;
}

/**
 * 采用后端返回的分页元信息，并把这一页的行交给调用方。
 *
 * <p>为什么要覆盖本地状态：`?size=` 会被后端夹到 100 以内、`page` 也可能是
 * 请求时那一刻的值。以响应为准，翻页条的"第 x / y 页"才不会和真实数据错位。
 * 响应缺失（例如接口 204 / 空体）时保持原状，只返回空数组。
 */
export function adoptPage<T>(state: PagingState, res: PageResult<T> | null | undefined): T[] {
  if (!res) return [];
  state.page = typeof res.page === "number" ? res.page : state.page;
  state.size = typeof res.size === "number" ? res.size : state.size;
  state.total = typeof res.total === "number" ? res.total : 0;
  state.pages = typeof res.pages === "number" ? res.pages : 0;
  return Array.isArray(res.items) ? res.items : [];
}

/**
 * 重拉某张列表的<b>当前页</b>；当前页空了且不是第 0 页时自动回退一页再拉。
 *
 * <p>典型场景：第 2 页只有一条待审核申请，管理员驳回了它 —— 直接重拉当前页会得到
 * 一张空表，用户还得自己点"上一页"。回退一页才是他想看到的。
 *
 * <p>`fetch` 返回 `null` 表示这次请求<b>失败</b>（调用方已经提示过）：此时既不改页码，
 * 也不回退 —— 失败不等于"这页是空的"。
 */
export async function reloadPage<T>(
  state: PagingState,
  fetch: (page: number) => Promise<T[] | null>
): Promise<void> {
  const page = state.page;
  const items = await fetch(page);
  if (items && items.length === 0 && page > 0) await fetch(page - 1);
}
