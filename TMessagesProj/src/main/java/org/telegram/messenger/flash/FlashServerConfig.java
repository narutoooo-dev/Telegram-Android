package org.telegram.messenger.flash;

/**
 * Flash Team own-server endpoints. Supabase project "Telegram"
 * (ref iupoiaczrjmuuiqawziy, eu-west-1). The publishable key is safe to embed
 * in the APK: every table is protected by RLS. NEVER embed a service-role /
 * secret key here or anywhere in the client.
 */
public final class FlashServerConfig {
    public static final String SUPABASE_URL = "https://iupoiaczrjmuuiqawziy.supabase.co";
    public static final String SUPABASE_PUBLISHABLE_KEY =
            "sb_publishable_nr1INyH3v42i7nRHU4eyAw_Ou6bCYnA";
    public static final String REST_URL = SUPABASE_URL + "/rest/v1";
    public static final String AUTH_URL = SUPABASE_URL + "/auth/v1";
    public static final String STORAGE_URL = SUPABASE_URL + "/storage/v1";
    public static final String REALTIME_WS_URL =
            "wss://iupoiaczrjmuuiqawziy.supabase.co/realtime/v1/websocket"
                    + "?apikey=" + SUPABASE_PUBLISHABLE_KEY + "&vsn=1.0.0";

    /** Reverse-WhatsApp verification number: filled once Meta Cloud API is set
     *  up (Naruto's dedicated WhatsApp Business number). Empty = phone login
     *  not yet active; email fallback stays available behind the original
     *  registration screens. Never hardcode a personal number here. */
    public static final String WHATSAPP_VERIFY_NUMBER = "";

    private FlashServerConfig() {}
}
