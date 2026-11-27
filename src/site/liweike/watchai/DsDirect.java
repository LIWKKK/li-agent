package site.liweike.watchai;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 直连 DeepSeek 官方 API —— 手表本地联网，不经过电脑中继。
 *
 * 为什么要有这条通道：
 *   中继依赖电脑开机 + DSH 在跑 + IPv6 地址没变，任一不满足手表就哑了。
 *   DeepSeek 开放 API 后，纯对话（问问题、要答案）手表自己能干，没必要绕一圈。
 *   中继只留给"指挥电脑上的 Agent"这类必须电脑参与的事。
 *
 * 只依赖官方接口，不用 PoW、不用网页令牌：
 *   POST https://api.deepseek.com/chat/completions   流式对话
 *   POST https://api.deepseek.com/v1/tools/search    联网搜索
 */
final class DsDirect {

    private static final String API_BASE = "https://api.deepseek.com";
    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 120000;

    /** 存的键名，和 Net 的令牌分开。 */
    private static final String PREF = "li";
    private static final String KEY_API_KEY = "ds_api_key";
    private static final String KEY_MODEL = "ds_model";
    private static final String KEY_SEARCH = "ds_search";

    private static final DsDirect INSTANCE = new DsDirect();
    private final ExecutorService pool = Executors.newFixedThreadPool(3);
    private final Handler main = new Handler(Looper.getMainLooper());

    static DsDirect get() { return INSTANCE; }

    private DsDirect() { }

    // ---------- 配置 ----------

    /** 首次运行自动填入的 Key（打包时内置；用户也可以自己改）。 */
    private static final String BUILTIN_KEY = "DEEPSEEK_API_KEY";

    static String apiKey(Context c) {
        String saved = c.getSharedPreferences(PREF, 0).getString(KEY_API_KEY, "");
        if (saved != null && saved.startsWith("sk-")) return saved;
        return BUILTIN_KEY;
    }

    static void setApiKey(Context c, String key) {
        c.getSharedPreferences(PREF, 0).edit().putString(KEY_API_KEY, key == null ? "" : key.trim()).apply();
    }

    static boolean hasKey(Context c) {
        String k = apiKey(c);
        return k != null && k.startsWith("sk-");
    }

    static String model(Context c) {
        return c.getSharedPreferences(PREF, 0).getString(KEY_MODEL, "deepseek-flash");
    }

    static void setModel(Context c, String id) {
        c.getSharedPreferences(PREF, 0).edit().putString(KEY_MODEL, id == null ? "deepseek-flash" : id).apply();
    }

    static boolean searchEnabled(Context c) {
        return c.getSharedPreferences(PREF, 0).getBoolean(KEY_SEARCH, true);
    }

    static void setSearch(Context c, boolean on) {
        c.getSharedPreferences(PREF, 0).edit().putBoolean(KEY_SEARCH, on).apply();
    }

    /** 官方模型清单（固定两个，不会被上游改）。 */
    static String[][] models() {
        return new String[][]{
                {"deepseek-flash", "V4.1-Flash", "响应快 · 日常够用"},
                {"deepseek-v4-pro", "V4-Pro", "推理更强 · 支持深度思考"},
        };
    }

    // ---------- 回调 ----------

    interface Stream {
        void onDelta(String text);
        void onThink(String think);
        void onDone(String fullText);
        void onError(String error);
    }

    interface Simple {
        void onResult(boolean ok, JSONObject value, String error);
    }

    // ---------- 联网搜索 ----------

    /**
     * 调 /v1/tools/search 拿实时结果。
     * 搜不到不抛错——退化成"不带搜索结果直接问"，用户至少能拿到模型自身知识。
     */
    void search(Context c, String query, final Simple cb) {
        final String key = apiKey(c);
        pool.execute(() -> {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(API_BASE + "/v1/tools/search").openConnection();
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(30000);
                if (conn instanceof javax.net.ssl.HttpsURLConnection) {
                    ((javax.net.ssl.HttpsURLConnection) conn).setSSLSocketFactory(
                            SSL.trustAllFactory());
                }
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("content-type", "application/json");
                conn.setRequestProperty("authorization", "Bearer " + key);

                JSONObject body = new JSONObject();
                body.put("query", query == null ? "" : query);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(body.toString().getBytes("UTF-8"));
                }

                int status = conn.getResponseCode();
                String text = readAll(status >= 200 && status < 300 ? conn.getInputStream() : conn.getErrorStream());
                if (status < 200 || status >= 300) {
                    main.post(() -> cb.onResult(false, null, "搜索失败 HTTP " + status));
                    return;
                }
                JSONObject value = new JSONObject(text);
                main.post(() -> cb.onResult(true, value, ""));
            } catch (Exception e) {
                main.post(() -> cb.onResult(false, null, "搜索失败：" + e.getMessage()));
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    // ---------- 流式对话 ----------

    /**
     * 发一条消息，流式回调。
     *
     * @param history 之前的对话（每项 {role, content}），可为 null
     */
    void chat(Context c, JSONArray history, String text, boolean thinking, final Stream cb) {
        final String key = apiKey(c);
        final String modelId = model(c);
        if (key == null || !key.startsWith("sk-")) {
            main.post(() -> cb.onError("还没有填 API Key"));
            return;
        }

        pool.execute(() -> {
            HttpURLConnection conn = null;
            StringBuilder answer = new StringBuilder();
            try {
                // 先联网搜索（可选）
                List<JSONObject> messages = new ArrayList<>();
                if (history != null) {
                    for (int i = 0; i < history.length(); i++) {
                        JSONObject m = history.optJSONObject(i);
                        if (m != null) messages.add(m);
                    }
                }

                if (searchEnabled(c)) {
                    try {
                        final JSONObject found = searchSync(key, text);
                        JSONArray results = found == null ? null : found.optJSONArray("results");
                        int n = results == null ? 0 : results.length();
                        if (n > 0) {
                            StringBuilder ctx = new StringBuilder();
                            for (int i = 0; i < Math.min(n, 5); i++) {
                                JSONObject r = results.optJSONObject(i);
                                if (r == null) continue;
                                ctx.append("[").append(i + 1).append("] ")
                                        .append(r.isNull("title") ? "" : r.optString("title", "")).append("\n")
                                        .append(cut(r.isNull("summary") ? "" : r.optString("summary", ""), 400)).append("\n")
                                        .append("来源：").append(r.isNull("url") ? "" : r.optString("url", "")).append("\n\n");
                            }
                            messages.add(new JSONObject().put("role", "system")
                                    .put("content", "以下是实时联网搜索结果，请据此回答并标注来源编号：\n\n" + ctx));
                        }
                    } catch (Exception ignored) {
                        // 搜索失败不影响对话
                    }
                }

                messages.add(new JSONObject().put("role", "user").put("content", text));

                JSONArray arr = new JSONArray();
                for (JSONObject m : messages) arr.put(m);

                JSONObject payload = new JSONObject();
                payload.put("model", modelId);
                payload.put("messages", arr);
                payload.put("stream", true);
                if (thinking) {
                    payload.put("thinking", new JSONObject().put("type", "enabled"));
                    payload.put("reasoning_effort", "high");
                }

                conn = (HttpURLConnection) new URL(API_BASE + "/chat/completions").openConnection();
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                if (conn instanceof javax.net.ssl.HttpsURLConnection) {
                    ((javax.net.ssl.HttpsURLConnection) conn).setSSLSocketFactory(
                            SSL.trustAllFactory());
                }
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setRequestProperty("content-type", "application/json");
                conn.setRequestProperty("authorization", "Bearer " + key);
                conn.setRequestProperty("accept", "text/event-stream");
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(payload.toString().getBytes("UTF-8"));
                }

                int status = conn.getResponseCode();
                if (status < 200 || status >= 300) {
                    String detail = readAll(conn.getErrorStream());
                    final String msg = "HTTP " + status + (detail.isEmpty() ? "" : "：" + cut(detail, 160));
                    main.post(() -> cb.onError(msg));
                    return;
                }

                BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), "UTF-8"));
                String line;
                boolean fin = false;
                while (!fin && (line = reader.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith(":")) continue;
                    if (!line.startsWith("data:")) continue;
                    String raw = line.substring(5).trim();
                    if ("[DONE]".equals(raw)) break;

                    JSONObject event;
                    try { event = new JSONObject(raw); } catch (Exception e) { continue; }
                    JSONArray choices = event.optJSONArray("choices");
                    if (choices == null || choices.length() == 0) continue;
                    JSONObject delta = choices.optJSONObject(0).optJSONObject("delta");
                    if (delta == null) continue;

                    // org.json 的坑：值本身是 JSON null 时，optString 返回字符串 "null"，
                    // 不加 isNull 判断就会把 "null" 当正文拼进气泡（实测出现过 nullnullnull）。
                    String reason = delta.isNull("reasoning_content")
                            ? "" : delta.optString("reasoning_content", "");
                    if (!reason.isEmpty()) {
                        final String r = reason;
                        main.post(() -> cb.onThink(r));
                    }
                    String content = delta.isNull("content") ? "" : delta.optString("content", "");
                    if (!content.isEmpty()) {
                        answer.append(content);
                        final String d = content;
                        main.post(() -> cb.onDelta(d));
                    }
                }
                reader.close();

                final String full = answer.toString();
                main.post(() -> cb.onDone(full));
            } catch (final Exception e) {
                main.post(() -> cb.onError(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    /** 同步版搜索，供 chat 内部用。 */
    private JSONObject searchSync(String key, String query) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(API_BASE + "/v1/tools/search").openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(20000);
            if (conn instanceof javax.net.ssl.HttpsURLConnection) {
                ((javax.net.ssl.HttpsURLConnection) conn).setSSLSocketFactory(SSL.trustAllFactory());
            }
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setRequestProperty("content-type", "application/json");
            conn.setRequestProperty("authorization", "Bearer " + key);
            JSONObject body = new JSONObject().put("query", query);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(body.toString().getBytes("UTF-8"));
            }
            if (conn.getResponseCode() != 200) return null;
            return new JSONObject(readAll(conn.getInputStream()));
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    // ---------- 工具 ----------

    private static String readAll(java.io.InputStream in) {
        if (in == null) return "";
        try (BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"))) {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static String cut(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}