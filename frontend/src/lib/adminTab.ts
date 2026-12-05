/**
 * 管理后台的两个区块，以及它们与 URL query 之间的<b>唯一</b>映射。
 *
 * <p>为什么要单独一个文件：区块状态记在 URL 里（`?tab=users` / `?tab=platform`），
 * "这条 URL 该进哪个区块"于是成了一段纯粹的、可以被单元验证的逻辑。
 * 把它留在页面组件的 `computed` 里，就只能靠人眼读代码来确认；
 * 抽出来后可以直接喂各种输入（缺省 / 合法值 / 拼错 / 数组）看结果。
 *
 * <p>两个区块各管什么：
 * <ul>
 *   <li>{@link ADMIN_TAB_USERS} -- 用户列表、新建用户、某个用户的详情（站点 / 会话 / 对话内容）；</li>
 *   <li>{@link ADMIN_TAB_PLATFORM} -- 总览、引擎、平台模型、待审核申请、部署记录、审计、平台设置。</li>
 * </ul>
 *
 * <p>默认区块是用户管理：管理员日常最常做的事是找人，不是改目录。
 */
export type AdminTab = "users" | "platform";

/** 用户管理（默认区块） */
export const ADMIN_TAB_USERS: AdminTab = "users";

/** 平台管理（引擎 / 模型 / 申请 / 部署 / 审计 / 设置） */
export const ADMIN_TAB_PLATFORM: AdminTab = "platform";

/** URL 里的参数名：`/admin?tab=platform` */
export const ADMIN_TAB_PARAM = "tab";

/** 缺省 / 认不出来时的落点 */
export const DEFAULT_ADMIN_TAB: AdminTab = ADMIN_TAB_USERS;

/**
 * 把 `route.query.tab` 解析成区块。
 *
 * <p>只认 {@link ADMIN_TAB_PLATFORM} 这一个字面值，其余全部落到默认区块：
 * <ul>
 *   <li>{@code undefined}（直接访问 `/admin`）→ 用户管理；</li>
 *   <li>{@code "users"} / {@code "platform"} → 对应的区块；</li>
 *   <li>拼错了（`?tab=Platform`、`?tab=admins`）→ 用户管理，而不是白屏或者报错；</li>
 *   <li>{@code ?tab=a&tab=b}（vue-router 给的是数组）→ 用户管理（数组 !== 字符串）。</li>
 * </ul>
 *
 * <p>参数类型写成 {@code unknown}：调用方传进来的是 vue-router 的
 * `LocationQueryValue | LocationQueryValue[]`，这里不需要它先做一次类型断定。
 */
export function parseAdminTab(raw: unknown): AdminTab {
  return raw === ADMIN_TAB_PLATFORM ? ADMIN_TAB_PLATFORM : DEFAULT_ADMIN_TAB;
}

/**
 * 切到某个区块时要写回 URL 的 query 片段。
 *
 * <p>只给出"要改成什么"，合并现有 query 由调用方做
 * （`{ ...route.query, [ADMIN_TAB_PARAM]: next }`）—— 它可能还带着别的参数。
 */
export function adminTabQuery(tab: AdminTab): Record<string, string> {
  return { [ADMIN_TAB_PARAM]: tab };
}
