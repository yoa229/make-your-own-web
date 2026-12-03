export interface User {
  id: string;
  name: string;
  handle: string;
  initial: string;
  email: string;
  role: "USER" | "ADMIN";
  siteLimit: number;
}

export interface Agent {
  id: string;
  name: string;
  vendor: string;
  version: string;
  description: string;
  accent: string;
  status: "ready" | "offline";
  models: string[];
  strengths: string[];
}

export interface Model {
  id: string;
  name: string;
  provider: string;
  protocol: "OpenAI" | "Anthropic";
  context: string;
  speed: string;
  note: string;
  badge: string;
  supportsVision: boolean;
  platformFree: boolean;
}

export interface Site {
  id: string;
  name: string;
  slug: string;
  tagline: string;
  description: string;
  category: string;
  accent: string;
  surface: string;
  template: string;
  agentId: string;
  modelId: string;
  status: string;
  visibility: "PUBLIC" | "PRIVATE";
  url: string;
  previewUrl: string;
  ownerName: string;
  ownerHandle: string;
  ownerInitial: string;
  mainSessionId: string;
  createdAt: string;
  updatedAt: string;
  publishedAt: string | null;
  visits: number;
  buildSeconds: number;
  sizeKb: number;
}

export interface ToolEvent {
  id: string;
  kind: "read" | "write" | "run" | "search" | "check";
  title: string;
  detail?: string;
  status: "running" | "done";
  duration?: number;
}

export interface Message {
  id: string;
  seq: number;
  role: "user" | "assistant" | "system";
  content: string;
  createdAt: string;
  events: ToolEvent[];
}

export interface Session {
  id: string;
  siteId: string;
  siteName: string;
  title: string;
  agentId: string;
  modelId: string;
  systemPrompt: string;
  status: string;
  tokens: number;
  contextUsed: number;
  createdAt: string;
  updatedAt: string;
  messages: Message[];
}

export interface Quota {
  freeTokens: number;
  usedTokens: number;
  remaining: number;
  sitesUsed: number;
  siteLimit: number;
  resetAt: string;
}

export interface Stats {
  publicSites: number;
  buildsToday: number;
  agentsOnline: number;
  avgBuildSeconds: number;
}

export interface Bootstrap {
  user: User;
  agents: Agent[];
  models: Model[];
  sites: Site[];
  publicSites: Site[];
  sessions: Session[];
  quota: Quota;
  stats: Stats;
}

export interface GitCommit {
  sha: string;
  shortSha: string;
  message: string;
  createdAt: string;
  files: number;
  insertions: number;
  deletions: number;
}

export interface AdminOverview {
  users: number;
  sites: number;
  runs: number;
  publicSites: number;
  estimatedCost: number;
  userList: {
    id: string;
    name: string;
    email: string;
    handle: string;
    role: string;
    suspended: boolean;
    siteCount: number;
    sessionCount: number;
    createdAt: string;
  }[];
  risks: {
    id: string;
    user: string;
    site: string;
    score: number;
    reason: string;
    status: string;
    createdAt: string;
  }[];
}

export interface StreamHandlers {
  onStatus?: (message: string) => void;
  onTool?: (event: ToolEvent) => void;
  onDelta?: (delta: string) => void;
  onDone?: (site: Site) => void;
  onError?: (message: string) => void;
}
