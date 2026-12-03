import { reactive, computed } from "vue";
import { api, ApiError, clearCsrf } from "@/lib/api";
import type { Bootstrap, Site, Session, User } from "@/types";

interface Toast {
  id: number;
  message: string;
  kind: "info" | "success" | "error";
}

const state = reactive({
  user: null as User | null,
  bootstrap: null as Bootstrap | null,
  publicSites: [] as Site[],
  publicStats: null as any,
  loading: false,
  initialized: false,
  toasts: [] as Toast[]
});

let initPromise: Promise<void> | null = null;
let toastId = 1;

export const app = {
  state,
  isAuthed: computed(() => !!state.user),
  sites: computed(() => state.bootstrap?.sites ?? []),
  sessions: computed(() => state.bootstrap?.sessions ?? []),
  quota: computed(() => state.bootstrap?.quota ?? null),
  agents: computed(() => state.bootstrap?.agents ?? []),
  models: computed(() => state.bootstrap?.models ?? []),
  quotaPercent: computed(() => {
    const q = state.bootstrap?.quota;
    if (!q || q.freeTokens === 0) return 0;
    return Math.min(100, Math.round((q.usedTokens / q.freeTokens) * 100));
  }),

  async init(force = false) {
    if (state.initialized && !force) return;
    if (initPromise && !force) return initPromise;
    initPromise = (async () => {
      state.loading = true;
      try {
        const user = await api<User>("/api/auth/me");
        state.user = user;
        await app.loadBootstrap();
      } catch (e) {
        if (!(e instanceof ApiError) || e.status !== 401) {
          console.warn("init failed", e);
        }
        state.user = null;
        state.bootstrap = null;
        await app.loadPublic();
      } finally {
        state.loading = false;
        state.initialized = true;
      }
    })();
    return initPromise;
  },

  async loadBootstrap() {
    const data = await api<Bootstrap>("/api/bootstrap");
    state.bootstrap = data;
    state.user = data.user;
    state.publicSites = data.publicSites;
    state.publicStats = data.stats;
  },

  async loadPublic() {
    try {
      const data = await api<{ sites: Site[]; stats: any }>("/api/public/center");
      state.publicSites = data.sites;
      state.publicStats = data.stats;
    } catch (e) {
      console.warn("public center unavailable", e);
    }
  },

  async demoLogin() {
    await api("/api/auth/demo", { method: "POST", body: "{}" });
    clearCsrf();
    await app.init(true);
  },

  async login(email: string, password: string) {
    await api("/api/auth/login", {
      method: "POST",
      body: JSON.stringify({ email, password })
    });
    clearCsrf();
    await app.init(true);
  },

  async register(email: string, password: string, name: string) {
    await api("/api/auth/register", {
      method: "POST",
      body: JSON.stringify({ email, password, name })
    });
    clearCsrf();
    await app.init(true);
  },

  async magicLink(email: string): Promise<string> {
    const res = await api<{ devLink: string }>("/api/auth/magic-link", {
      method: "POST",
      body: JSON.stringify({ email })
    });
    return res.devLink;
  },

  async consumeMagic(token: string) {
    await api("/api/auth/magic-link/consume", {
      method: "POST",
      body: JSON.stringify({ token })
    });
    clearCsrf();
    await app.init(true);
  },

  async logout() {
    try {
      await api("/api/auth/logout", { method: "POST", body: "{}" });
    } catch {}
    clearCsrf();
    state.user = null;
    state.bootstrap = null;
    await app.loadPublic();
    location.href = "/";
  },

  async refresh() {
    if (!state.user) return app.loadPublic();
    await app.loadBootstrap();
  },

  site(id: string): Site | undefined {
    return state.bootstrap?.sites.find((s) => s.id === id)
      ?? state.publicSites.find((s) => s.id === id);
  },

  session(id: string): Session | undefined {
    return state.bootstrap?.sessions.find((s) => s.id === id);
  },

  notify(message: string, kind: Toast["kind"] = "info") {
    const id = toastId++;
    state.toasts.push({ id, message, kind });
    setTimeout(() => {
      const i = state.toasts.findIndex((t) => t.id === id);
      if (i >= 0) state.toasts.splice(i, 1);
    }, 3600);
  }
};
