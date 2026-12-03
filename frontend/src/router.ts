import { createRouter, createWebHistory } from "vue-router";
import { app } from "@/stores/app";

const router = createRouter({
  history: createWebHistory(),
  routes: [
    { path: "/", name: "home", component: () => import("@/views/HomeView.vue") },
    { path: "/center", name: "center", component: () => import("@/views/CenterView.vue") },
    { path: "/login", name: "login", component: () => import("@/views/LoginView.vue"), meta: { public: true } },
    { path: "/magic", name: "magic", component: () => import("@/views/MagicView.vue"), meta: { public: true } },
    { path: "/sites", name: "sites", component: () => import("@/views/SitesView.vue"), meta: { auth: true } },
    { path: "/sites/:id", name: "site", component: () => import("@/views/SiteDetailView.vue"), meta: { auth: true } },
    { path: "/studio/:id", name: "studio", component: () => import("@/views/StudioView.vue"), meta: { auth: true } },
    { path: "/agents", name: "agents", component: () => import("@/views/AgentsView.vue"), meta: { auth: true } },
    { path: "/settings", name: "settings", component: () => import("@/views/SettingsView.vue"), meta: { auth: true } },
    { path: "/admin", name: "admin", component: () => import("@/views/AdminView.vue"), meta: { auth: true, admin: true } }
  ],
  scrollBehavior(to, from, saved) {
    if (saved) return saved;
    if (to.hash) return { el: to.hash, behavior: "smooth" };
    return { top: 0 };
  }
});

router.beforeEach(async (to) => {
  if (!app.state.initialized) await app.init();
  if (to.meta.auth && !app.state.user) {
    return { name: "login", query: { next: to.fullPath } };
  }
  if (to.meta.admin && app.state.user?.role !== "ADMIN") {
    return { name: "home" };
  }
  if (to.name === "login" && app.state.user) {
    return { name: "home" };
  }
  return true;
});

export default router;
