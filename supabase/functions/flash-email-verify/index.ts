// flash-email-verify: account-email link/change/resend/verify for the
// original Telegram Settings screen. Login stays phone + bot; this only
// proves ownership of the linked (recovery) email.
//
// Secrets (Supabase Edge Function secrets, set securely, never in chat):
//   RESEND_API_KEY  - provider API key (Resend; swap sendEmail() for
//                     another provider/SMTP relay if preferred)
//   EMAIL_FROM      - verified sender, e.g. "Flash Messenger <no-reply@your-domain>"
// SUPABASE_URL / SUPABASE_SERVICE_ROLE_KEY / SUPABASE_ANON_KEY are
// injected by the platform. Without RESEND_API_KEY/EMAIL_FROM the
// function returns FLASH_EMAIL_NOT_CONFIGURED (friendly in-app) and
// sends nothing - it never fakes a sent code.
//
// Rules: 6-digit code, 10-minute expiry, 5 verify attempts, 60-second
// resend cooldown, max 5 sends/hour/account. Only a salted SHA-256 hash
// of the code is stored; the code is never returned or logged.

import { createClient } from "jsr:@supabase/supabase-js@2";

const CODE_TTL_MS = 10 * 60 * 1000;
const RESEND_COOLDOWN_MS = 60 * 1000;
const MAX_SENDS_PER_HOUR = 5;
const MAX_ATTEMPTS = 5;

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "Content-Type": "application/json" },
  });
}

function mask(email: string): string {
  const [local, domain] = email.split("@");
  if (!domain) return "***";
  return (local.length <= 2 ? "***" : local.slice(0, 2) + "***") + "@" + domain;
}

async function hashCode(userId: string, email: string, code: string) {
  const data = new TextEncoder().encode(`${userId}:${email}:${code}`);
  const digest = await crypto.subtle.digest("SHA-256", data);
  return [...new Uint8Array(digest)]
    .map((b) => b.toString(16).padStart(2, "0")).join("");
}

function timingSafeEqual(a: string, b: string): boolean {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}

async function sendEmail(to: string, code: string): Promise<boolean> {
  const apiKey = Deno.env.get("RESEND_API_KEY");
  const from = Deno.env.get("EMAIL_FROM");
  if (!apiKey || !from) return false;
  const res = await fetch("https://api.resend.com/emails", {
    method: "POST",
    headers: {
      "Authorization": `Bearer ${apiKey}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify({
      from,
      to: [to],
      subject: "Your Flash Messenger verification code",
      text:
        `Your verification code is ${code}. It expires in 10 minutes.\n` +
        `If you did not request this, ignore this email.`,
    }),
  });
  if (!res.ok) {
    // Provider status only; never log the code or the full address.
    console.error("email provider rejected send, status", res.status);
  }
  return res.ok;
}

Deno.serve(async (req) => {
  if (req.method !== "POST") return json({ error: "FLASH_ERROR" }, 405);

  const authHeader = req.headers.get("Authorization") ?? "";
  const userClient = createClient(
    Deno.env.get("SUPABASE_URL")!,
    Deno.env.get("SUPABASE_ANON_KEY")!,
    { global: { headers: { Authorization: authHeader } } },
  );
  const { data: userData, error: userError } =
    await userClient.auth.getUser();
  const user = userData?.user;
  if (userError || !user) return json({ error: "AUTH_KEY_UNREGISTERED" }, 401);

  let body: Record<string, unknown>;
  try {
    body = await req.json();
  } catch {
    return json({ error: "FLASH_ERROR" }, 400);
  }
  const action = String(body.action ?? "");
  const email = String(body.email ?? "").trim().toLowerCase();
  const purpose = String(body.purpose ?? "").slice(0, 64);
  if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email)) {
    return json({ error: "EMAIL_INVALID" }, 400);
  }

  const admin = createClient(
    Deno.env.get("SUPABASE_URL")!,
    Deno.env.get("SUPABASE_SERVICE_ROLE_KEY")!,
  );
  const now = Date.now();

  if (action === "send") {
    if (!Deno.env.get("RESEND_API_KEY") || !Deno.env.get("EMAIL_FROM")) {
      return json({ error: "FLASH_EMAIL_NOT_CONFIGURED" }, 503);
    }
    const { data: existing } = await admin
      .from("email_verifications")
      .select("*")
      .eq("user_id", user.id)
      .maybeSingle();
    let sendCount = 1;
    let windowStarted = new Date(now).toISOString();
    if (existing) {
      const lastSent = new Date(existing.last_sent_at).getTime();
      if (now - lastSent < RESEND_COOLDOWN_MS) {
        return json({ error: "FLOOD_WAIT_60" }, 420);
      }
      const windowAge = now - new Date(existing.window_started_at).getTime();
      if (windowAge < 60 * 60 * 1000) {
        if (existing.send_count >= MAX_SENDS_PER_HOUR) {
          return json({ error: "FLOOD_WAIT_3600" }, 420);
        }
        sendCount = existing.send_count + 1;
        windowStarted = existing.window_started_at;
      }
    }
    const code = String(
      crypto.getRandomValues(new Uint32Array(1))[0] % 1000000,
    ).padStart(6, "0");
    const { error: upsertError } = await admin
      .from("email_verifications")
      .upsert({
        user_id: user.id,
        email,
        code_hash: await hashCode(user.id, email, code),
        purpose,
        attempts: 0,
        send_count: sendCount,
        window_started_at: windowStarted,
        last_sent_at: new Date(now).toISOString(),
        expires_at: new Date(now + CODE_TTL_MS).toISOString(),
      });
    if (upsertError) return json({ error: "FLASH_ERROR" }, 500);
    if (!(await sendEmail(email, code))) {
      // Do not leave a live code the user never received.
      await admin.from("email_verifications").delete()
        .eq("user_id", user.id);
      return json({ error: "FLASH_EMAIL_NOT_CONFIGURED" }, 503);
    }
    return json({ ok: true, email_pattern: mask(email), length: 6 });
  }

  if (action === "verify") {
    const code = String(body.code ?? "").trim();
    const { data: row } = await admin
      .from("email_verifications")
      .select("*")
      .eq("user_id", user.id)
      .maybeSingle();
    if (!row || row.email !== email) {
      return json({ error: "EMAIL_CODE_INVALID" }, 400);
    }
    if (new Date(row.expires_at).getTime() < now) {
      await admin.from("email_verifications").delete()
        .eq("user_id", user.id);
      return json({ error: "EMAIL_CODE_EXPIRED" }, 400);
    }
    if (row.attempts >= MAX_ATTEMPTS) {
      await admin.from("email_verifications").delete()
        .eq("user_id", user.id);
      return json({ error: "EMAIL_CODE_EXPIRED" }, 400);
    }
    const candidate = await hashCode(user.id, email, code);
    if (!timingSafeEqual(candidate, row.code_hash)) {
      await admin.from("email_verifications")
        .update({ attempts: row.attempts + 1 })
        .eq("user_id", user.id);
      return json({ error: "EMAIL_CODE_INVALID" }, 400);
    }
    // Verified: link/change persists on the phone account for recovery.
    const { error: profileError } = await admin
      .from("profiles")
      .update({
        recovery_email: email,
        recovery_email_verified_at: new Date(now).toISOString(),
      })
      .eq("id", user.id);
    if (profileError) return json({ error: "FLASH_ERROR" }, 500);
    await admin.from("email_verifications").delete()
      .eq("user_id", user.id);
    return json({ ok: true, email_pattern: mask(email) });
  }

  return json({ error: "FLASH_ERROR" }, 400);
});
