// SimHelper — root-side SIM/USIM reader for Lab Master's labrootd.
//
// Runs as root through `app_process` (labrootd's `sim` command, 127.0.0.1:9092), so the
// TelephonyManager permission checks pass (uid 0) and the card files are read over a USIM
// logical channel (TS 102 221); the modem's basic channel is left alone.
//
// Commands (one line of JSON on stdout):
//   info                 sim state, iccid, imsi, number, operator, cards, subscriptions
//   dump                 info + curated USIM/MF files (FCP + records/binary) + AID probe
//   aids [aid ...]       logical-channel SELECT probe for the default and extra AIDs
//   read <fid>           one EF by FID (2F.. under MF, others under ADF USIM)
//   apdu <hex>           raw command APDU on a USIM logical channel (no SW-added; 6Cxx retried)
//   raw <hex>            raw command APDU on the basic channel (shared with the modem; read only)
//
// Reference: ETSI TS 31.102 (USIM files), TS 31.121/31.102 AIDs, TelephonyManager.icc* API.
import android.content.Context;
import android.os.Looper;
import android.telephony.IccOpenLogicalChannelResponse;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.telephony.UiccCardInfo;
import org.json.JSONArray;
import org.json.JSONObject;

public class SimHelper {
    static TelephonyManager tm;
    static Context sCtx;
    static final String USIM_AID = "A0000000871002";

    /** Curated USIM (ADF) files: FID -> name. Missing ones simply do not answer SELECT. */
    static final String[][] USIM_FILES = {
        {"6F05", "EF_LI"}, {"6F07", "EF_IMSI"}, {"6F31", "EF_HPPLMN"}, {"6F38", "EF_UST"},
        {"6F3A", "EF_ADN"}, {"6F3B", "EF_FDN"}, {"6F3C", "EF_SMS"}, {"6F40", "EF_MSISDN"},
        {"6F42", "EF_SMSP"}, {"6F43", "EF_SMSS"}, {"6F46", "EF_SPN"}, {"6F47", "EF_SPDI"},
        {"6F49", "EF_SDN"}, {"6F61", "EF_PLMNwAcT"}, {"6F62", "EF_OPLMNwAcT"},
        {"6F63", "EF_HPLMNwAcT"}, {"6F78", "EF_ACC"}, {"6F7B", "EF_FPLMN"},
        {"6F7E", "EF_LOCI"}, {"6FAD", "EF_AD"},
    };

    static final String[][] DEFAULT_AIDS = {
        {"A0000000871002", "USIM (TS 31.102)"},
        {"A0000000871004", "ISIM (TS 31.103)"},
        {"A0000000871006", "CSIM"},
        {"A0000000871002FF86FFFF89FFFFFFFF", "USIM completo (16 B)"},
        {"A000000151000000", "GlobalPlatform ISD"},
    };

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02X", x & 0xFF));
        return sb.toString();
    }

    static byte[] unhex(String s) {
        s = s.replaceAll("[^0-9A-Fa-f]", "");
        if (s.length() % 2 != 0) return null;
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
        return out;
    }

    static boolean ok(String r) { return r != null && r.length() >= 4 && r.endsWith("9000"); }

    static String stripSw(String r) { return r.length() >= 4 ? r.substring(0, r.length() - 4) : ""; }

    static Context systemContext() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = at.getMethod("systemMain").invoke(null);
        return (Context) at.getMethod("getSystemContext").invoke(thread);
    }

    static void initTelephony(Context ctx) throws Exception {
        // app_process does not run the SystemServer bootstrap; set the telephony service manager
        // singleton the framework expects (no-op when it is already initialised).
        try {
            Class<?> tfi = Class.forName("android.telephony.TelephonyFrameworkInitializer");
            Class<?> tsm = Class.forName("android.os.TelephonyServiceManager");
            java.lang.reflect.Constructor<?> c = tsm.getDeclaredConstructor();
            c.setAccessible(true);
            Object mgr = c.newInstance();
            java.lang.reflect.Method set = tfi.getDeclaredMethod("setTelephonyServiceManager", tsm);
            set.setAccessible(true);
            set.invoke(null, mgr);
        } catch (Throwable ignored) {
        }
        tm = (TelephonyManager) ctx.getSystemService(Context.TELEPHONY_SERVICE);
    }

    static String stateName(int st) {
        switch (st) {
            case 0: return "ABSENT";
            case 1: return "PIN_REQUIRED";
            case 2: return "PUK_REQUIRED";
            case 3: return "NETWORK_LOCKED";
            case 4: return "NOT_READY";
            case 5: return "READY";
            case 6: return "NOT_AVAILABLE";
            case 7: return "PERM_DISABLED";
            default: return "UNKNOWN_" + st;
        }
    }

    static JSONObject info() throws Exception {
        JSONObject o = new JSONObject();
        try {
            int st = tm.getSimState();
            o.put("state", st);
            o.put("stateName", stateName(st));
        } catch (Throwable t) { try { o.put("stateError", String.valueOf(t)); } catch (Throwable ignored) { } }
        try { o.put("iccid", tm.getSimSerialNumber()); } catch (Throwable t) { }
        try { o.put("imsi", tm.getSubscriberId()); } catch (Throwable t) { }
        try { o.put("number", tm.getLine1Number()); } catch (Throwable t) { }
        try { o.put("operator", tm.getSimOperator()); } catch (Throwable t) { }
        try { o.put("operatorName", tm.getSimOperatorName()); } catch (Throwable t) { }
        try { o.put("country", tm.getSimCountryIso()); } catch (Throwable t) { }
        try { o.put("networkCountry", tm.getNetworkCountryIso()); } catch (Throwable t) { }
        try { o.put("simType", tm.getSimCarrierId()); } catch (Throwable t) { }
        try {
            JSONArray cards = new JSONArray();
            for (UiccCardInfo c : tm.getUiccCardsInfo()) {
                cards.put(new JSONObject().put("slot", c.getSlotIndex()).put("iccid", c.getIccId() == null ? "" : c.getIccId()));
            }
            o.put("cards", cards);
        } catch (Throwable t) { }
        try {
            SubscriptionManager sm = (SubscriptionManager) sCtx.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE);
            JSONArray subs = new JSONArray();
            if (sm != null) {
                for (SubscriptionInfo s : sm.getActiveSubscriptionInfoList()) {
                    subs.put(new JSONObject()
                        .put("subId", s.getSubscriptionId())
                        .put("slot", s.getSimSlotIndex())
                        .put("carrier", String.valueOf(s.getCarrierName()))
                        .put("country", s.getCountryIso())
                        .put("iccid", s.getIccId()));
                }
            }
            o.put("subs", subs);
        } catch (Throwable t) { }
        return o;
    }

    static int openChannel(String aid) {
        try {
            IccOpenLogicalChannelResponse r = tm.iccOpenLogicalChannel(aid, 0);
            if (r != null && r.getChannel() != IccOpenLogicalChannelResponse.INVALID_CHANNEL) return r.getChannel();
        } catch (Throwable t) { }
        return -1;
    }

    static void closeChannel(int ch) {
        try { tm.iccCloseLogicalChannel(ch); } catch (Throwable t) { }
    }

    /** Sends one 5-byte-header APDU (+ optional data) on a logical channel; retries 6Cxx with the exact Le. */
    static String transmit(int ch, String apduHex) {
        byte[] a = unhex(apduHex);
        if (a == null || a.length < 5) return "6700";
        String hdr = apduHex.substring(0, 10);
        String data = apduHex.substring(10);
        try {
            String r = tm.iccTransmitApduLogicalChannel(ch,
                    Integer.parseInt(hdr.substring(0, 2), 16),
                    Integer.parseInt(hdr.substring(2, 4), 16),
                    Integer.parseInt(hdr.substring(4, 6), 16),
                    Integer.parseInt(hdr.substring(6, 8), 16),
                    Integer.parseInt(hdr.substring(8, 10), 16), data);
            if (r != null && r.length() >= 4 && r.startsWith("6C") && a.length == 5) {
                r = tm.iccTransmitApduLogicalChannel(ch,
                        Integer.parseInt(hdr.substring(0, 2), 16),
                        Integer.parseInt(hdr.substring(2, 4), 16),
                        Integer.parseInt(hdr.substring(4, 6), 16),
                        Integer.parseInt(hdr.substring(6, 8), 16),
                        Integer.parseInt(r.substring(2, 4), 16), "");
            }
            return r == null ? "" : r.toUpperCase();
        } catch (Throwable t) {
            return "E0" + String.format("%02X", t.getClass().getSimpleName().length());
        }
    }

    static String basic(String apduHex) {
        byte[] a = unhex(apduHex);
        if (a == null || a.length < 5) return "6700";
        String hdr = apduHex.substring(0, 10);
        String data = apduHex.substring(10);
        try {
            String r = tm.iccTransmitApduBasicChannel(
                    Integer.parseInt(hdr.substring(0, 2), 16),
                    Integer.parseInt(hdr.substring(2, 4), 16),
                    Integer.parseInt(hdr.substring(4, 6), 16),
                    Integer.parseInt(hdr.substring(6, 8), 16),
                    Integer.parseInt(hdr.substring(8, 10), 16), data);
            if (r != null && r.length() >= 4 && r.startsWith("6C") && a.length == 5) {
                r = tm.iccTransmitApduBasicChannel(
                        Integer.parseInt(hdr.substring(0, 2), 16),
                        Integer.parseInt(hdr.substring(2, 4), 16),
                        Integer.parseInt(hdr.substring(4, 6), 16),
                        Integer.parseInt(hdr.substring(6, 8), 16),
                        Integer.parseInt(r.substring(2, 4), 16), "");
            }
            return r == null ? "" : r.toUpperCase();
        } catch (Throwable t) {
            return "E0" + String.format("%02X", t.getClass().getSimpleName().length());
        }
    }

    /** Parses a FCP response (62 <len>) and returns the file size (tag 80) or -1. */
    static int fcpSize(String fcpHex) {
        byte[] b = unhex(fcpHex);
        if (b == null) return -1;
        int[] pos = {0};
        return walkSize(b, pos, b.length, 0);
    }

    static int walkSize(byte[] b, int[] pos, int end, int depth) {
        while (pos[0] + 2 <= end) {
            int tag = b[pos[0]] & 0xFF;
            int len = b[pos[0] + 1] & 0xFF;
            pos[0] += 2;
            if (pos[0] + len > end) return -1;
            if ((tag & 0x20) != 0) {
                int[] sub = {pos[0]};
                int r = walkSize(b, sub, pos[0] + len, depth + 1);
                if (r >= 0) return r;
                pos[0] += len;
                continue;
            }
            if (tag == 0x80 && len >= 1 && len <= 2) {
                int v = 0;
                for (int i = 0; i < len; i++) v = (v << 8) | (b[pos[0] + i] & 0xFF);
                return v;
            }
            pos[0] += len;
        }
        return -1;
    }

    static JSONObject readFile(int ch, String fid, String name) throws Exception {
        JSONObject o = new JSONObject();
        String sel = transmit(ch, "00A4000402" + fid);
        o.put("fid", fid);
        o.put("name", name);
        if (!ok(sel)) {
            o.put("select", sel);
            return null;
        }
        String fcp = stripSw(sel);
        o.put("fcp", fcp);
        int size = fcpSize(fcp);
        if (size > 0 && size <= 512) {
            String rd = transmit(ch, "00B00000" + String.format("%02X", Math.min(size, 255)));
            if (ok(rd)) {
                o.put("kind", "binary");
                o.put("data", stripSw(rd));
                return o;
            }
        }
        JSONArray recs = new JSONArray();
        for (int rec = 1; rec <= 16; rec++) {
            String rd = transmit(ch, "00B2" + String.format("%02X", rec) + "04" + "20");
            if (!ok(rd)) break;
            recs.put(stripSw(rd));
        }
        if (recs.length() > 0) {
            o.put("kind", "records");
            o.put("records", recs);
            return o;
        }
        o.put("kind", "unreadable");
        return o;
    }

    static JSONArray readUnderMf(int ch) throws Exception {
        JSONArray out = new JSONArray();
        String mf = transmit(ch, "00A4000C023F00");
        if (!ok(mf)) return out;
        for (String[] f : new String[][]{{"2FE2", "EF_ICCID"}, {"2F00", "EF_DIR"}}) {
            JSONObject r = readFile(ch, f[0], f[1]);
            if (r != null) out.put(r);
        }
        transmit(ch, "00A4000C027FFF"); // back to ADF USIM
        return out;
    }

    static JSONArray aids(JSONArray extra) throws Exception {
        JSONArray out = new JSONArray();
        java.util.List<String[]> list = new java.util.ArrayList<>();
        for (String[] d : DEFAULT_AIDS) list.add(d);
        if (extra != null) {
            for (int i = 0; i < extra.length(); i++) list.add(new String[]{extra.optString(i), "personalizado"});
        }
        for (String[] d : list) {
            try {
                IccOpenLogicalChannelResponse r = tm.iccOpenLogicalChannel(d[0], 0);
                boolean open = r != null && r.getChannel() != IccOpenLogicalChannelResponse.INVALID_CHANNEL;
                JSONObject o = new JSONObject().put("aid", d[0]).put("name", d[1]).put("open", open);
                if (r != null) o.put("status", r.getStatus());
                if (open) {
                    o.put("channel", r.getChannel());
                    closeChannel(r.getChannel());
                }
                out.put(o);
            } catch (Throwable t) {
                out.put(new JSONObject().put("aid", d[0]).put("name", d[1]).put("open", false).put("error", String.valueOf(t)));
            }
        }
        return out;
    }

    static JSONObject dump() throws Exception {
        JSONObject out = new JSONObject();
        try { out.put("ok", true); } catch (Throwable ignored) { }
        try { out.put("info", info()); } catch (Throwable t) { }
        int ch = openChannel(USIM_AID);
        if (ch < 0) {
            try { out.put("usim", new JSONObject().put("error", "no abre el canal USIM (¿PIN o sin SIM?)")); } catch (Throwable ignored) { }
        } else {
            try {
                JSONArray files = new JSONArray();
                for (String[] f : USIM_FILES) {
                    JSONObject r = readFile(ch, f[0], f[1]);
                    if (r != null) files.put(r);
                }
                JSONObject usim = new JSONObject().put("aid", USIM_AID).put("files", files).put("mf", readUnderMf(ch));
                out.put("usim", usim);
            } catch (Throwable t) {
                try { out.put("usim", new JSONObject().put("error", String.valueOf(t))); } catch (Throwable ignored) { }
            } finally {
                closeChannel(ch);
            }
        }
        try { out.put("aids", aids(null)); } catch (Throwable t) { }
        return out;
    }

    public static void main(String[] argv) {
        Looper.prepare();
        JSONObject res = new JSONObject();
        try {
            Context ctx = systemContext();
            sCtx = ctx;
            initTelephony(ctx);
            String cmd = argv.length > 0 ? argv[0] : "info";
            if (cmd.equals("info")) {
                res.put("ok", true).put("info", info());
            } else if (cmd.equals("dump")) {
                res = dump();
            } else if (cmd.equals("aids")) {
                JSONArray extra = new JSONArray();
                for (int i = 1; i < argv.length; i++) extra.put(argv[i]);
                res.put("ok", true).put("aids", aids(extra));
            } else if (cmd.equals("read") && argv.length >= 2) {
                String fid = argv[1].toUpperCase().replaceAll("[^0-9A-F]", "");
                int ch = openChannel(USIM_AID);
                if (ch < 0) {
                    res.put("ok", false).put("error", "no abre el canal USIM");
                } else {
                    try {
                        JSONObject r;
                        if (fid.startsWith("2F")) {
                            transmit(ch, "00A4000C027FFF");
                            JSONArray mf = readUnderMf(ch);
                            r = null;
                            for (int i = 0; i < mf.length(); i++) {
                                JSONObject f = mf.getJSONObject(i);
                                if (fid.equals(f.optString("fid"))) r = f;
                            }
                        } else {
                            r = readFile(ch, fid, "EF_" + fid);
                        }
                        if (r == null) res.put("ok", false).put("error", "no existe o no selecciona " + fid);
                        else res.put("ok", true).put("file", r);
                    } finally {
                        closeChannel(ch);
                    }
                }
            } else if (cmd.equals("apdu") && argv.length >= 2) {
                int ch = openChannel(USIM_AID);
                if (ch < 0) {
                    res.put("ok", false).put("error", "no abre el canal USIM");
                } else {
                    try {
                        res.put("ok", true).put("rsp", transmit(ch, argv[1].toUpperCase()));
                    } finally {
                        closeChannel(ch);
                    }
                }
            } else if (cmd.equals("raw") && argv.length >= 2) {
                res.put("ok", true).put("rsp", basic(argv[1].toUpperCase()));
            } else {
                res.put("ok", false).put("error", "comando desconocido: " + cmd);
            }
        } catch (Throwable t) {
            try { res.put("ok", false).put("error", t.getClass().getSimpleName() + ": " + t.getMessage()); } catch (Throwable ignored) { }
        }
        System.out.println(res.toString());
        System.out.flush();
    }
}
