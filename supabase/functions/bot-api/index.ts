// Flash Bot API — Telegram Bot API-compatible subset on Naruto's server.
// URL shape:  POST /functions/v1/bot-api/bot<token>/<method>
// Methods: getMe, sendMessage, getUpdates (long-poll), setWebhook,
// deleteWebhook, getWebhookInfo, answerInlineQuery, answerCallbackQuery,
// getMyCommands, setMyCommands, deleteMyCommands, getChat, sendChatAction,
// editMessageText, deleteMessage.
// Auth: the bot token itself; only its sha256 exists in the DB
// (bot_api_auth RPC, service-role only). verify_jwt=false on deploy.
// Webhook delivery: retry queue in bot_updates; delivery is attempted on
// setWebhook and opportunistically on any Bot API call for that bot, plus
// POST /__deliver guarded by BOT_API_CRON_SECRET for a future cron/pg_net
// scheduler (no scheduler is configured yet — honest limit).
const SUPABASE_URL = Deno.env.get("SUPABASE_URL") ?? "";
const SERVICE_KEY = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") ?? "";
const CRON_SECRET = Deno.env.get("BOT_API_CRON_SECRET") ?? "";

async function sha256Hex(text: string): Promise<string> {
  const buf = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(text));
  return [...new Uint8Array(buf)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

async function rest(path: string, method: string, body?: unknown) {
  const res = await fetch(`${SUPABASE_URL}${path}`, {
    method,
    headers: {
      apikey: SERVICE_KEY,
      Authorization: `Bearer ${SERVICE_KEY}`,
      "Content-Type": "application/json",
      Prefer: "return=representation",
    },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const json = await res.json().catch(() => ({}));
  return { status: res.status, json };
}

function ok(result: unknown) {
  return Response.json({ ok: true, result });
}
function fail(code: number, description: string) {
  return Response.json({ ok: false, error_code: code, description }, { status: code });
}

type Bot = Record<string, any>;

function botUser(bot: Bot) {
  return {
    id: bot.numeric_id,
    is_bot: true,
    first_name: bot.display_name ?? "",
    username: bot.username,
    can_join_groups: !!bot.can_join_groups,
    can_read_all_group_messages: !!bot.can_read_all_group_messages,
    supports_inline_queries: !!bot.supports_inline,
  };
}

async function authBot(token: string): Promise<Bot | null> {
  if (!/^\d+:[0-9a-f]{64}$/.test(token)) return null;
  const hash = await sha256Hex(token);
  const { json } = await rest("/rest/v1/rpc/bot_api_auth", "POST", {
    p_token_hash: hash,
  });
  return json && typeof json === "object" && json.id ? json : null;
}

async function resolveChat(bot: Bot, chatId: unknown) {
  // Returns { chat } row or null. chat_id: @username, user numeric_id,
  // or chat numeric_id (group/channel the bot belongs to / its DM chat).
  const raw = String(chatId ?? "").trim();
  if (!raw) return null;
  if (raw.startsWith("@") || !/^-?\d+$/.test(raw)) {
    const username = raw.replace(/^@/, "").toLowerCase();
    const { json } = await rest(
      `/rest/v1/profiles?username=eq.${encodeURIComponent(username)}&select=*`, "GET");
    const user = Array.isArray(json) ? json[0] : null;
    return user ? dmChat(bot, user) : null;
  }
  const numeric = Math.abs(Number(raw));
  const { json: chats } = await rest(
    `/rest/v1/chats?numeric_id=eq.${numeric}&select=*`, "GET");
  const chat = Array.isArray(chats) ? chats[0] : null;
  if (chat && (chat.bot_id === bot.id || chat.type !== "direct")) return chat;
  const { json: users } = await rest(
    `/rest/v1/profiles?numeric_id=eq.${numeric}&select=*`, "GET");
  const user = Array.isArray(users) ? users[0] : null;
  return user ? dmChat(bot, user) : null;
}

async function dmChat(bot: Bot, user: Record<string, any>) {
  const { json: existing } = await rest(
    `/rest/v1/chats?bot_id=eq.${bot.id}&type=eq.direct&owner_id=eq.${user.id}&select=*`,
    "GET");
  if (Array.isArray(existing) && existing[0]) return existing[0];
  const { json: created } = await rest("/rest/v1/chats", "POST", {
    type: "direct", title: bot.display_name, owner_id: user.id, bot_id: bot.id,
  });
  const chat = Array.isArray(created) ? created[0] : null;
  if (!chat) return null;
  await rest("/rest/v1/chat_members", "POST", {
    chat_id: chat.id, user_id: user.id, role: "member",
  });
  return chat;
}

function messageObject(bot: Bot, chat: Record<string, any>, msg: Record<string, any>) {
  return {
    message_id: Math.abs(hashCode(msg.id)),
    message_uuid: msg.id,
    from: botUser(bot),
    chat: {
      id: chat.numeric_id,
      type: chat.type === "direct" ? "private" : chat.type === "channel" ? "channel" : "supergroup",
      title: chat.title ?? undefined,
      username: chat.username ?? undefined,
    },
    date: Math.floor(new Date(msg.created_at).getTime() / 1000),
    // Forum topic id = root service seq (v45); 1 is General.
    message_thread_id: msg.topic_seq && msg.topic_seq !== 1
      ? msg.topic_seq
      : undefined,
    is_topic_message: !!(msg.topic_seq && msg.topic_seq !== 1),
    text: msg.text ?? undefined,
  };
}

function hashCode(s: string): number {
  let h = 0;
  for (let i = 0; i < s.length; i++) h = (Math.imul(31, h) + s.charCodeAt(i)) | 0;
  return h;
}

function webhookUrlAllowed(url: string): boolean {
  try {
    const u = new URL(url);
    if (u.protocol !== "https:") return false;
    const host = u.hostname.toLowerCase();
    if (host === "localhost" || host.endsWith(".local") || host.endsWith(".internal")) return false;
    if (/^(10\.|127\.|192\.168\.|169\.254\.|172\.(1[6-9]|2\d|3[01])\.)/.test(host)) return false;
    if (host === "::1" || host.startsWith("fe80:") || host.startsWith("fc") || host.startsWith("fd")) return false;
    return true;
  } catch {
    return false;
  }
}

// Deliver due webhook updates for one bot (retry queue with backoff).
async function deliverWebhook(bot: Bot): Promise<number> {
  if (!bot.webhook_url) return 0;
  const { json: due } = await rest(
    `/rest/v1/bot_updates?bot_id=eq.${bot.id}&status=eq.pending` +
      `&next_retry_at=lte.${new Date().toISOString()}&order=id.asc&limit=20&select=*`,
    "GET");
  if (!Array.isArray(due) || due.length === 0) return 0;
  const { json: secrets } = await rest(
    `/rest/v1/bot_webhook_secrets?bot_id=eq.${bot.id}&select=secret`, "GET");
  const secret = Array.isArray(secrets) ? secrets[0]?.secret : null;
  let delivered = 0;
  for (const row of due) {
    const update = { update_id: row.id, ...row.update };
    let error = "";
    try {
      const res = await fetch(bot.webhook_url, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          ...(secret ? { "X-Telegram-Bot-Api-Secret-Token": secret } : {}),
        },
        body: JSON.stringify(update),
        signal: AbortSignal.timeout(10000),
      });
      if (!res.ok) error = `HTTP ${res.status}`;
      await res.text().catch(() => "");
    } catch (e) {
      error = String(e).slice(0, 300);
    }
    if (!error) {
      delivered++;
      await rest(`/rest/v1/bot_updates?id=eq.${row.id}`, "PATCH", {
        status: "delivered", delivered_at: new Date().toISOString(),
        attempts: row.attempts + 1, last_error: null,
      });
    } else {
      const attempts = row.attempts + 1;
      const backoff = Math.min(2 ** attempts, 300);
      await rest(`/rest/v1/bot_updates?id=eq.${row.id}`, "PATCH", {
        status: attempts >= 10 ? "failed" : "pending",
        attempts, last_error: error,
        next_retry_at: new Date(Date.now() + backoff * 1000).toISOString(),
      });
      await rest(`/rest/v1/bots?id=eq.${bot.id}`, "PATCH", {
        webhook_last_error: error,
        webhook_last_error_at: new Date().toISOString(),
      });
      break; // preserve order; retry later
    }
  }
  return delivered;
}

Deno.serve(async (req) => {
  const url = new URL(req.url);
  const parts = url.pathname.split("/").filter(Boolean);
  // .../bot-api/bot<token>/<method>  or  .../bot-api/__deliver
  const tail = parts.slice(parts.indexOf("bot-api") + 1);

  if (tail[0] === "__deliver") {
    if (!CRON_SECRET || req.headers.get("x-flash-cron-secret") !== CRON_SECRET) {
      return fail(403, "Forbidden");
    }
    const { json: bots } = await rest(
      "/rest/v1/bots?webhook_url=not.is.null&is_active=eq.true&deleted_at=is.null&select=*",
      "GET");
    let total = 0;
    for (const bot of Array.isArray(bots) ? bots : []) {
      total += await deliverWebhook(bot);
    }
    return ok({ delivered: total });
  }

  const tokenPart = tail[0] ?? "";
  const method = tail[1] ?? "";
  if (!tokenPart.startsWith("bot") || !method) return fail(404, "Not Found");
  const bot = await authBot(tokenPart.slice(3));
  if (!bot) return fail(401, "Unauthorized");

  const params: Record<string, any> = {};
  for (const [k, v] of url.searchParams) params[k] = v;
  if (req.method === "POST") {
    const body = await req.json().catch(() => ({}));
    Object.assign(params, body);
  }

  // Opportunistic webhook delivery for this bot (retry queue drain).
  if (bot.webhook_url && method !== "getUpdates") {
    // @ts-ignore EdgeRuntime is provided by Supabase
    globalThis.EdgeRuntime?.waitUntil?.(deliverWebhook(bot).catch(() => 0));
  }

  switch (method) {
    case "getMe":
      return ok(botUser(bot));

    case "getMyCommands":
      return ok(Array.isArray(bot.commands) ? bot.commands : []);

    case "setMyCommands": {
      const commands = Array.isArray(params.commands) ? params.commands : null;
      if (!commands) return fail(400, "Bad Request: commands not specified");
      for (const c of commands) {
        if (!/^[a-z0-9_]{1,32}$/.test(c?.command ?? "") || !c?.description) {
          return fail(400, "Bad Request: invalid command");
        }
      }
      const text = commands.map((c: any) => `${c.command} - ${c.description}`).join("\n");
      await rest(`/rest/v1/bots?id=eq.${bot.id}`, "PATCH", {
        commands, commands_text: text,
      });
      return ok(true);
    }

    case "deleteMyCommands":
      await rest(`/rest/v1/bots?id=eq.${bot.id}`, "PATCH", {
        commands: [], commands_text: "",
      });
      return ok(true);

    case "getBusinessConnection": {
      const connectionId = String(params.business_connection_id ?? "");
      if (!connectionId) {
        return fail(400, "Bad Request: business_connection_id not specified");
      }
      const { json: rows } = await rest(
        "/rest/v1/user_settings?select=user_id,business", "GET");
      for (const row of Array.isArray(rows) ? rows : []) {
        const bots = row.business?.connected_bots ?? [];
        const cfg = bots.find((b: any) =>
          b.bot_id === bot.id &&
          (b.connection_id ?? `${row.user_id}:${bot.id}`) === connectionId);
        if (cfg) {
          const { json: owners } = await rest(
            `/rest/v1/profiles?id=eq.${row.user_id}` +
              "&select=numeric_id,first_name,display_name,username",
            "GET");
          const owner = Array.isArray(owners) ? owners[0] : null;
          return ok({
            id: connectionId,
            user: {
              id: owner?.numeric_id,
              is_bot: false,
              first_name: owner?.first_name ?? owner?.display_name ?? "",
              username: owner?.username ?? undefined,
            },
            user_chat_id: owner?.numeric_id,
            date: cfg.date ?? 0,
            rights: cfg.rights ?? { reply: cfg.can_reply !== false },
            is_enabled: true,
          });
        }
      }
      return fail(400, "Bad Request: business connection not found");
    }

    case "sendMessage": {
      const text = String(params.text ?? "");
      if (!text) return fail(400, "Bad Request: message text is empty");
      if (text.length > 4096) return fail(400, "Bad Request: message is too long");
      // Business bot replying on behalf of the Premium owner: the
      // server RPC enforces connection, reply right, recipients,
      // paused peers and Premium; chat_id is the customer's id.
      if (params.business_connection_id) {
        const { status, json } = await rest(
          "/rest/v1/rpc/flash_business_bot_send", "POST", {
            p_bot: bot.id,
            p_connection_id: String(params.business_connection_id),
            p_chat_numeric: Number(params.chat_id ?? 0),
            p_text: text,
          });
        if (status >= 300 || !json?.message_uuid) {
          const detail = String(json?.message ?? "send failed");
          return fail(400, `Bad Request: ${detail}`);
        }
        await rest(`/rest/v1/bots?id=eq.${bot.id}`, "PATCH", {
          last_used_at: new Date().toISOString(),
        });
        return ok({
          message_id: json.message_id,
          message_uuid: json.message_uuid,
          business_connection_id: String(params.business_connection_id),
          chat: { id: Number(params.chat_id), type: "private" },
          date: json.date,
          text: json.text,
        });
      }
      const chat = await resolveChat(bot, params.chat_id);
      if (!chat) return fail(400, "Bad Request: chat not found");
      // message_thread_id (forum topic root seq) / reply_parameters:
      // resolve to the topic root message so the v45 trigger threads
      // the bot message into that topic, not General.
      const row: Record<string, any> = {
        chat_id: chat.id, sender_bot_id: bot.id, text, kind: "text",
      };
      const threadId = Number(params.message_thread_id ?? 0);
      if (threadId > 1) {
        const { json: topics } = await rest(
          `/rest/v1/forum_topics?chat_id=eq.${chat.id}` +
            `&root_seq=eq.${threadId}&select=root_message_id`,
          "GET",
        );
        const topic = Array.isArray(topics) ? topics[0] : null;
        if (!topic?.root_message_id) {
          return fail(400, "Bad Request: message thread not found");
        }
        row.thread_root_id = topic.root_message_id;
        row.reply_to_id = topic.root_message_id;
      }
      const { status, json } = await rest("/rest/v1/messages", "POST", row);
      const msg = Array.isArray(json) ? json[0] : null;
      if (status >= 300 || !msg) return fail(500, "Internal Server Error: send failed");
      await rest(`/rest/v1/bots?id=eq.${bot.id}`, "PATCH", {
        last_used_at: new Date().toISOString(),
      });
      return ok(messageObject(bot, chat, msg));
    }

    case "editMessageText": {
      const uuid = params.message_uuid;
      if (!uuid || !params.text) {
        return fail(400, "Bad Request: message_uuid and text required on this server");
      }
      const { json } = await rest(
        `/rest/v1/messages?id=eq.${uuid}&sender_bot_id=eq.${bot.id}`, "PATCH",
        { text: String(params.text), edited_at: new Date().toISOString() });
      const msg = Array.isArray(json) ? json[0] : null;
      if (!msg) return fail(400, "Bad Request: message not found");
      const chat = await resolveChat(bot, params.chat_id);
      return ok(chat ? messageObject(bot, chat, msg) : true);
    }

    case "deleteMessage": {
      const uuid = params.message_uuid;
      if (!uuid) return fail(400, "Bad Request: message_uuid required on this server");
      await rest(`/rest/v1/messages?id=eq.${uuid}&sender_bot_id=eq.${bot.id}`, "PATCH", {
        deleted_at: new Date().toISOString(),
      });
      return ok(true);
    }

    case "getChat": {
      const chat = await resolveChat(bot, params.chat_id);
      if (!chat) return fail(400, "Bad Request: chat not found");
      return ok({
        id: chat.numeric_id,
        type: chat.type === "direct" ? "private" : chat.type,
        title: chat.title ?? undefined,
        username: chat.username ?? undefined,
        description: chat.description ?? undefined,
      });
    }

    case "sendChatAction":
      return ok(true);

    case "getUpdates": {
      if (bot.webhook_url) {
        return fail(409, "Conflict: can't use getUpdates method while webhook is active");
      }
      const offset = Number(params.offset ?? 0);
      const limit = Math.min(Math.max(Number(params.limit ?? 100), 1), 100);
      const timeout = Math.min(Math.max(Number(params.timeout ?? 0), 0), 25);
      if (offset > 0) {
        await rest(
          `/rest/v1/bot_updates?bot_id=eq.${bot.id}&id=lt.${offset}&status=eq.pending`,
          "PATCH", { status: "delivered", delivered_at: new Date().toISOString() });
      }
      const deadline = Date.now() + timeout * 1000;
      for (;;) {
        const { json } = await rest(
          `/rest/v1/bot_updates?bot_id=eq.${bot.id}&status=eq.pending` +
            (offset > 0 ? `&id=gte.${offset}` : "") +
            `&order=id.asc&limit=${limit}&select=id,update`,
          "GET");
        const rows = Array.isArray(json) ? json : [];
        if (rows.length > 0 || Date.now() >= deadline) {
          return ok(rows.map((r: any) => ({ update_id: r.id, ...r.update })));
        }
        await new Promise((r) => setTimeout(r, 1000));
      }
    }

    case "setWebhook": {
      const hook = String(params.url ?? "");
      if (!hook) return fail(400, "Bad Request: url not specified");
      if (!webhookUrlAllowed(hook)) {
        return fail(400, "Bad Request: webhook url must be public https");
      }
      const maxConn = Math.min(Math.max(Number(params.max_connections ?? 40), 1), 100);
      await rest(`/rest/v1/bots?id=eq.${bot.id}`, "PATCH", {
        webhook_url: hook,
        webhook_max_connections: maxConn,
        webhook_allowed_updates: params.allowed_updates ?? null,
        webhook_last_error: null, webhook_last_error_at: null,
      });
      if (params.secret_token) {
        await rest("/rest/v1/bot_webhook_secrets?on_conflict=bot_id", "POST", {
          bot_id: bot.id, secret: String(params.secret_token),
          updated_at: new Date().toISOString(),
        });
      } else {
        await rest(`/rest/v1/bot_webhook_secrets?bot_id=eq.${bot.id}`, "DELETE");
      }
      if (params.drop_pending_updates) {
        await rest(
          `/rest/v1/bot_updates?bot_id=eq.${bot.id}&status=eq.pending`, "PATCH",
          { status: "dropped" });
      }
      bot.webhook_url = hook;
      // @ts-ignore EdgeRuntime is provided by Supabase
      globalThis.EdgeRuntime?.waitUntil?.(deliverWebhook(bot).catch(() => 0));
      return ok(true);
    }

    case "deleteWebhook": {
      await rest(`/rest/v1/bots?id=eq.${bot.id}`, "PATCH", { webhook_url: null });
      await rest(`/rest/v1/bot_webhook_secrets?bot_id=eq.${bot.id}`, "DELETE");
      if (params.drop_pending_updates) {
        await rest(
          `/rest/v1/bot_updates?bot_id=eq.${bot.id}&status=eq.pending`, "PATCH",
          { status: "dropped" });
      }
      return ok(true);
    }

    case "getWebhookInfo": {
      const { json } = await rest(
        `/rest/v1/bot_updates?bot_id=eq.${bot.id}&status=eq.pending&select=id`, "GET");
      return ok({
        url: bot.webhook_url ?? "",
        has_custom_certificate: false,
        pending_update_count: Array.isArray(json) ? json.length : 0,
        last_error_date: bot.webhook_last_error_at
          ? Math.floor(new Date(bot.webhook_last_error_at).getTime() / 1000)
          : undefined,
        last_error_message: bot.webhook_last_error ?? undefined,
        max_connections: bot.webhook_max_connections ?? 40,
        allowed_updates: bot.webhook_allowed_updates ?? undefined,
      });
    }

    case "answerInlineQuery": {
      const qid = String(params.inline_query_id ?? "");
      if (!qid) return fail(400, "Bad Request: inline_query_id not specified");
      const { status } = await rest(
        "/rest/v1/bot_inline_results?on_conflict=query_id", "POST", {
          query_id: qid, bot_id: bot.id,
          results: Array.isArray(params.results) ? params.results : [],
          cache_time: Number(params.cache_time ?? 300),
          is_personal: !!params.is_personal,
        });
      if (status >= 300) return fail(500, "Internal Server Error: answer failed");
      return ok(true);
    }

    case "answerCallbackQuery":
      return ok(true);

    default:
      return fail(404, `Not Found: method ${method} is not supported on this server yet`);
  }
});
