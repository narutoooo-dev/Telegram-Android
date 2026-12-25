// FCM push sender (Supabase Edge Function, verify_jwt=true).
//
// Secret (Supabase Edge Function secrets, entered securely by Naruto in
// the dashboard, NEVER in chat / repo / app):
//   FIREBASE_SERVICE_ACCOUNT_JSON  - full Firebase service-account JSON
//                                    for project telegram-2a7cf
// SUPABASE_URL / SUPABASE_SERVICE_ROLE_KEY / SUPABASE_ANON_KEY are
// injected by Supabase.
//
// Until FIREBASE_SERVICE_ACCOUNT_JSON is set this returns
// 503 {"error":"not_configured"} honestly and sends nothing.
//
// Request types (caller is the signed-in user; title/body are ALWAYS
// derived server-side from the database, never trusted from the client,
// so nobody can push arbitrary text to arbitrary users):
//   {"type":"message","message_id":"<uuid>"}
//       Caller must be the message sender. Pushes every other chat
//       member who has a device token and has not muted the chat.
//       Silent/scheduled/deleted messages are skipped.
//   {"type":"call","to_user_id":"<uuid>","video":false}
//       Caller rings the callee. Requires a recent call_signals
//       'request' row from caller to callee, or a shared direct chat.
//   {"type":"login_alert","message_id":"<uuid>"}
//       Caller just signed in; server verifies the stored official
//       login-alert message and pushes the account's other devices.
//   {"type":"announce","user_id":"<uuid>","title":"...","body":"..."}
//       Owner/admin only (official announcements).
//
// FCM payload is DATA-ONLY, high priority, so a killed app wakes in
// GcmPushListenerService -> FlashPush.handlePush and shows the
// notification with the original icon/open-chat intent. A notification
// payload would bypass that and lose chat routing/actions.
const SA = Deno.env.get("FIREBASE_SERVICE_ACCOUNT_JSON") ?? "";
const SUPABASE_URL = Deno.env.get("SUPABASE_URL") ?? "";
const SERVICE_KEY = Deno.env.get("SUPABASE_SERVICE_ROLE_KEY") ?? "";
const ANON_KEY = Deno.env.get("SUPABASE_ANON_KEY") ?? "";

const UUID_RE =
  /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

async function rest(path: string, init: RequestInit = {}) {
  const res = await fetch(`${SUPABASE_URL}/rest/v1/${path}`, {
    ...init,
    headers: {
      apikey: SERVICE_KEY,
      Authorization: `Bearer ${SERVICE_KEY}`,
      "Content-Type": "application/json",
      ...(init.headers ?? {}),
    },
  });
  const text = await res.text();
  let json: unknown = null;
  try { json = text ? JSON.parse(text) : null; } catch { /* keep null */ }
  return { status: res.status, json };
}

async function callerId(req: Request): Promise<string | null> {
  const auth = req.headers.get("Authorization") ?? "";
  if (!auth.startsWith("Bearer ")) return null;
  const res = await fetch(`${SUPABASE_URL}/auth/v1/user`, {
    headers: { apikey: ANON_KEY, Authorization: auth },
  });
  if (!res.ok) return null;
  const user = await res.json().catch(() => null);
  return typeof user?.id === "string" ? user.id : null;
}

// Same mapping the app uses (FlashBridge.longId): msb ^ lsb, 53 bits.
function longId(uuid: string): string {
  const hex = uuid.replaceAll("-", "");
  const msb = BigInt("0x" + hex.slice(0, 16));
  const lsb = BigInt("0x" + hex.slice(16));
  let id = (msb ^ lsb) & ((1n << 53n) - 1n);
  if (id === 0n) id = 1n;
  return id.toString();
}

function displayName(p: Record<string, unknown> | null): string {
  if (!p) return "Flash";
  const first = String(p.first_name ?? "").trim();
  const last = String(p.last_name ?? "").trim();
  const name = `${first} ${last}`.trim() ||
    String(p.display_name ?? "").trim() ||
    (p.username ? `@${p.username}` : "");
  return name || "Flash";
}

async function fcmAccessToken(sa: Record<string, string>): Promise<string> {
  const now = Math.floor(Date.now() / 1000);
  const enc = (o: unknown) =>
    btoa(JSON.stringify(o)).replaceAll("+", "-").replaceAll("/", "_")
      .replaceAll("=", "");
  const unsigned = `${enc({ alg: "RS256", typ: "JWT" })}.${enc({
    iss: sa.client_email,
    scope: "https://www.googleapis.com/auth/firebase.messaging",
    aud: "https://oauth2.googleapis.com/token",
    iat: now,
    exp: now + 3600,
  })}`;
  const pem = sa.private_key.replace(/-----[^-]+-----/g, "").replace(/\s/g, "");
  const key = await crypto.subtle.importKey(
    "pkcs8",
    Uint8Array.from(atob(pem), (c) => c.charCodeAt(0)),
    { name: "RSASSA-PKCS1-v1_5", hash: "SHA-256" },
    false,
    ["sign"],
  );
  const sig = await crypto.subtle.sign(
    "RSASSA-PKCS1-v1_5",
    key,
    new TextEncoder().encode(unsigned),
  );
  const jwt = `${unsigned}.${
    btoa(String.fromCharCode(...new Uint8Array(sig)))
      .replaceAll("+", "-").replaceAll("/", "_").replaceAll("=", "")
  }`;
  const tokenRes = await fetch("https://oauth2.googleapis.com/token", {
    method: "POST",
    headers: { "Content-Type": "application/x-www-form-urlencoded" },
    body: `grant_type=urn:ietf:params:oauth:grant-type:jwt-bearer&assertion=${jwt}`,
  });
  const access = (await tokenRes.json().catch(() => ({}))).access_token;
  if (!access) throw new Error("fcm_oauth_failed");
  return access;
}

async function sendToUsers(
  userIds: string[],
  data: Record<string, string>,
  ttlSeconds: number,
  excludeDeviceKeyHash?: string | null,
): Promise<{ sent: number; tokens: number }> {
  const unique = [...new Set(userIds)].filter((u) => UUID_RE.test(u));
  if (unique.length === 0) return { sent: 0, tokens: 0 };
  const { json } = await rest(
    `device_tokens?user_id=in.(${unique.join(",")})&select=user_id,token,package_name,device_key_hash`,
  );
  const rows = (Array.isArray(json) ? json : []).filter(
    (r) => !excludeDeviceKeyHash || r.device_key_hash !== excludeDeviceKeyHash,
  );
  if (rows.length === 0) return { sent: 0, tokens: 0 };

  const sa = JSON.parse(SA);
  const access = await fcmAccessToken(sa);
  let sent = 0;
  for (const row of rows) {
    const r = await fetch(
      `https://fcm.googleapis.com/v1/projects/${sa.project_id}/messages:send`,
      {
        method: "POST",
        headers: {
          Authorization: `Bearer ${access}`,
          "Content-Type": "application/json",
        },
        body: JSON.stringify({
          message: {
            token: row.token,
            // Multi-account: stamp the recipient so the device
            // opens that account + chat, not the selected account.
            data: { ...data, recipient_id: String(row.user_id ?? "") },
            android: {
              priority: "HIGH",
              ttl: `${ttlSeconds}s`,
              // Collapse per chat/call so a burst does not stack.
              collapse_key: `${row.user_id}:${data.chat_id || data.flash_type}`,
            },
          },
        }),
      },
    );
    if (r.ok) {
      sent++;
    } else if (r.status === 404 || r.status === 410) {
      // Stale/unregistered token: drop it so it stops failing forever.
      await rest(`device_tokens?token=eq.${encodeURIComponent(row.token)}&user_id=eq.${row.user_id}`, {
        method: "DELETE",
      });
    }
  }
  return { sent, tokens: rows.length };
}

Deno.serve(async (req) => {
  if (req.method !== "POST") {
    return Response.json({ error: "method_not_allowed" }, { status: 405 });
  }
  if (!SA) {
    return Response.json({ error: "not_configured" }, { status: 503 });
  }
  const caller = await callerId(req);
  if (!caller) return Response.json({ error: "unauthorized" }, { status: 401 });
  const body = await req.json().catch(() => ({}));
  const type = String(body.type ?? "message");

  try {
    if (type === "message") {
      const messageId = String(body.message_id ?? "");
      if (!UUID_RE.test(messageId)) {
        return Response.json({ error: "bad_request" }, { status: 400 });
      }
      const { json: msgs } = await rest(
        `messages?id=eq.${messageId}&select=id,chat_id,sender_id,text,kind,silent,scheduled_at,deleted_at,seq,topic_id,topic_seq`,
      );
      const msg = Array.isArray(msgs) ? msgs[0] : null;
      if (!msg) return Response.json({ error: "not_found" }, { status: 404 });
      if (msg.sender_id !== caller) {
        return Response.json({ error: "forbidden" }, { status: 403 });
      }
      if (msg.silent || msg.deleted_at ||
          (msg.scheduled_at && new Date(msg.scheduled_at) > new Date())) {
        return Response.json({ sent: 0, skipped: "silent_or_scheduled" });
      }
      const { json: chats } = await rest(
        `chats?id=eq.${msg.chat_id}&select=id,type,title`,
      );
      const chat = Array.isArray(chats) ? chats[0] : null;
      const { json: members } = await rest(
        `chat_members?chat_id=eq.${msg.chat_id}&select=user_id,is_muted,role`,
      );
      let recipients = (Array.isArray(members) ? members : [])
        .filter((m) => m.user_id !== caller && !m.is_muted &&
          m.role !== "banned")
        .map((m) => m.user_id);
      // Per-topic mute (v45 forum_topic_members.notify_settings):
      // muting one topic must silence its pushes, not the whole forum.
      let topicTitle = "";
      if (msg.topic_id) {
        const { json: topics } = await rest(
          `forum_topics?id=eq.${msg.topic_id}&select=title,is_general`,
        );
        const topic = Array.isArray(topics) ? topics[0] : null;
        if (topic && !topic.is_general) topicTitle = String(topic.title ?? "");
        const { json: topicMembers } = await rest(
          `forum_topic_members?topic_id=eq.${msg.topic_id}` +
            `&select=user_id,notify_settings`,
        );
        const nowSec = Math.floor(Date.now() / 1000);
        const muted = new Set(
          (Array.isArray(topicMembers) ? topicMembers : [])
            .filter((tm) => {
              const n = tm.notify_settings ?? {};
              return n.silent === true ||
                (typeof n.mute_until === "number" && n.mute_until > nowSec);
            })
            .map((tm) => tm.user_id),
        );
        recipients = recipients.filter((id) => !muted.has(id));
      }
      const { json: senders } = await rest(
        `profiles?id=eq.${caller}&select=id,username,display_name,first_name,last_name`,
      );
      const senderName = displayName(
        Array.isArray(senders) ? senders[0] : null,
      );
      const isDirect = !chat || chat.type === "direct" || chat.type === "private";
      const title = isDirect
        ? senderName
        : topicTitle
        ? `${chat.title || senderName} · ${topicTitle}`
        : (chat.title || senderName);
      const text = String(msg.text ?? "").trim();
      const preview = text
        ? (isDirect ? text : `${senderName}: ${text}`)
        : (isDirect ? "New message" : `${senderName} sent a message`);
      const result = await sendToUsers(recipients, {
        flash_type: "message",
        title: title.slice(0, 120),
        body: preview.slice(0, 500),
        chat_id: String(msg.chat_id),
        message_id: String(msg.id),
        sender_id: caller,
        sender_dialog_id: longId(caller),
        // Direct chats open by userId; group/channel by chatId (original
        // LaunchActivity extras). chat_dialog_id is 0 for direct.
        chat_dialog_id: isDirect ? "0" : longId(String(msg.chat_id)),
        chat_type: String(chat?.type ?? "direct"),
        // Original openchat topic routing (v45): topic root seq +
        // message seq; General is topic 1.
        topic_id: String(msg.topic_seq ?? 0),
        message_seq: String(msg.seq ?? 0),
      }, 86400);
      return Response.json(result);
    }

    if (type === "call") {
      const toUser = String(body.to_user_id ?? "");
      if (!UUID_RE.test(toUser) || toUser === caller) {
        return Response.json({ error: "bad_request" }, { status: 400 });
      }
      // Require proof of a real call attempt: a recent request signal,
      // or a shared direct chat between caller and callee.
      const since = new Date(Date.now() - 2 * 60 * 1000).toISOString();
      const { json: signals } = await rest(
        `call_signals?from_user_id=eq.${caller}&to_user_id=eq.${toUser}` +
          `&kind=eq.request&created_at=gte.${encodeURIComponent(since)}&select=id`,
      );
      let allowed = Array.isArray(signals) && signals.length > 0;
      if (!allowed) {
        const { json: mine } = await rest(
          `chat_members?user_id=eq.${caller}&select=chat_id,chats!inner(type)`,
        );
        const directIds = (Array.isArray(mine) ? mine : [])
          .filter((m) => m.chats?.type === "direct" ||
            m.chats?.type === "private")
          .map((m) => m.chat_id);
        if (directIds.length > 0) {
          const { json: shared } = await rest(
            `chat_members?user_id=eq.${toUser}&chat_id=in.(${directIds.join(",")})&select=chat_id`,
          );
          allowed = Array.isArray(shared) && shared.length > 0;
        }
      }
      if (!allowed) {
        return Response.json({ error: "forbidden" }, { status: 403 });
      }
      const { json: callers } = await rest(
        `profiles?id=eq.${caller}&select=id,username,display_name,first_name,last_name`,
      );
      const name = displayName(Array.isArray(callers) ? callers[0] : null);
      const video = body.video === true;
      const result = await sendToUsers([toUser], {
        flash_type: "call",
        title: name.slice(0, 120),
        body: video ? "Incoming video call" : "Incoming call",
        chat_id: "",
        sender_id: caller,
        sender_dialog_id: longId(caller),
        chat_dialog_id: "0",
        video: video ? "1" : "0",
      }, 45);
      return Response.json(result);
    }

    if (type === "login_alert") {
      const messageId = String(body.message_id ?? "");
      if (!UUID_RE.test(messageId)) {
        return Response.json({ error: "bad_request" }, { status: 400 });
      }
      const { json: msgs } = await rest(
        `messages?id=eq.${messageId}&select=id,chat_id,sender_bot_id,text,media,seq`,
      );
      const msg = Array.isArray(msgs) ? msgs[0] : null;
      const media = (msg?.media ?? {}) as Record<string, unknown>;
      if (!msg || media.flash_kind !== "login_alert" || !msg.sender_bot_id) {
        return Response.json({ error: "not_found" }, { status: 404 });
      }
      // Only the account owner of that alert session may trigger it,
      // and only for their own account's other devices.
      const { json: sessions } = await rest(
        `user_sessions?alert_message_id=eq.${messageId}&select=user_id,device_key_hash`,
      );
      const session = Array.isArray(sessions) ? sessions[0] : null;
      if (!session || session.user_id !== caller) {
        return Response.json({ error: "forbidden" }, { status: 403 });
      }
      const firstLine = String(msg.text ?? "").split("\n")[0].trim();
      const result = await sendToUsers([caller], {
        flash_type: "message",
        title: "Flash Messenger",
        body: (firstLine || "New login detected").slice(0, 500),
        chat_id: String(msg.chat_id),
        message_id: String(msg.id),
        sender_id: String(msg.sender_bot_id),
        sender_dialog_id: longId(String(msg.sender_bot_id)),
        chat_dialog_id: "0",
        chat_type: "direct",
        topic_id: "0",
        message_seq: String(msg.seq ?? 0),
      }, 86400, session.device_key_hash ?? null);
      return Response.json(result);
    }

    if (type === "announce") {
      const { json: me } = await rest(
        `profiles?id=eq.${caller}&select=role`,
      );
      const role = Array.isArray(me) ? me[0]?.role : null;
      if (role !== "owner" && role !== "admin") {
        return Response.json({ error: "forbidden" }, { status: 403 });
      }
      const userId = String(body.user_id ?? "");
      if (!UUID_RE.test(userId)) {
        return Response.json({ error: "bad_request" }, { status: 400 });
      }
      const result = await sendToUsers([userId], {
        flash_type: "message",
        title: String(body.title ?? "Flash").slice(0, 120),
        body: String(body.body ?? "").slice(0, 500),
        chat_id: "",
        sender_id: caller,
        sender_dialog_id: longId(caller),
        chat_dialog_id: "0",
      }, 86400);
      return Response.json(result);
    }

    return Response.json({ error: "bad_request" }, { status: 400 });
  } catch (_e) {
    return Response.json({ error: "push_failed" }, { status: 502 });
  }
});

