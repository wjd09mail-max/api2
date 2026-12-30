package com.stockalert.core;

import com.stockalert.core.Store.Logx;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * ☁️ 구글 Firebase 백업 / 불러오기 (Realtime Database REST + 이메일 로그인)
 *
 * 저장 위치: {db}/stockalert/{uid}/{kr|us}/
 *   index/{yyyyMMdd}  → 그날 요약 (매매 수, 실현손익, 저장 시각 …)
 *   days/{yyyyMMdd}   → 설정(키 제외) · 스토리 · 당일 매매 기록 · 조건검색 검출
 * 키움/카카오 키, 비밀번호는 올리지 않음.
 */
public final class Cloud {
    private final Store cfg;
    private final Engine eng;
    private final Trader tr;
    private final Story story;
    private final Account acc;

    private String idToken = "", uid = "";
    private long tokenExp = 0;
    private volatile String lastMsg = "";
    private volatile long lastAt = 0;
    private String lastHash = "";

    /** 시험용: Firebase 주소 바꾸기 */
    static String AUTH_BASE = "https://identitytoolkit.googleapis.com";

    public Cloud(Store cfg, Engine eng, Trader tr, Story story, Account acc) {
        this.cfg = cfg;
        this.eng = eng;
        this.tr = tr;
        this.story = story;
        this.acc = acc;
        Thread t = new Thread(this::autoLoop, "cloud");
        t.setDaemon(true);
        t.start();
        Thread lt = new Thread(this::logLoop, "cloud-log");
        lt.setDaemon(true);
        lt.start();
    }

    // ───────── 📜 로그 파일 → 클라우드 (10분마다, 하루치 1개를 덮어쓰기) ─────────
    static long LOG_MS = System.getenv("STOCK_ALERT_LOG_SEC") != null ? Long.parseLong(System.getenv("STOCK_ALERT_LOG_SEC")) * 1000 : 600_000;
    private static final int LOG_MAX = 900_000;            // 올리는 글자 수 상한 (넘으면 최근 것만)
    private volatile String logMsg = "";
    private volatile long logAt = 0;
    private long logSize = -1;
    private String logDay = "";

    boolean logOn() {
        Object v = cfg.sec("firebase").get("log");
        return v == null || Json.b(v);          // 기본 켜짐
    }

    public synchronized Object[] uploadLog(boolean force) {
        try {
            Logx.flush();
            File f = Logx.todayFile();
            if (f == null || !f.exists()) return new Object[]{false, "오늘 로그가 아직 없습니다"};
            String day = f.getName().replace(".log", "");
            if (!force && f.length() == logSize && day.equals(logDay)) return new Object[]{true, "바뀐 내용 없음"};
            String txt = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            boolean cut = txt.length() > LOG_MAX;
            if (cut) {
                txt = txt.substring(txt.length() - LOG_MAX);
                int nl = txt.indexOf('\n');
                if (nl >= 0) txt = txt.substring(nl + 1);
            }
            int lines = 0;
            for (int i = 0; i < txt.length(); i++) if (txt.charAt(i) == '\n') lines++;
            rtdb("PUT", "/log", Json.map("day", day, "time", Trader.hms(), "saved", (double) System.currentTimeMillis(),
                    "lines", (double) lines, "cut", cut, "app", AppCore.VERSION, "text", txt));
            logSize = f.length();
            logDay = day;
            logAt = System.currentTimeMillis();
            logMsg = "📜 로그 올림 " + Trader.hms() + " · " + lines + "줄" + (cut ? " (최근 것만)" : "");
            return new Object[]{true, logMsg};
        } catch (Exception e) {
            logMsg = "📜 로그 올리기 실패: " + e.getMessage();
            Logx.add(logMsg, "debug");
            return new Object[]{false, logMsg};
        }
    }

    /** 클라우드에 있는 로그 (다른 폰에서 확인용) */
    public Object[] readLog() {
        try {
            Object o = rtdb("GET", "/log", null);
            if (o == null) return new Object[]{false, "클라우드에 올린 로그가 없습니다"};
            return new Object[]{true, "", o};
        } catch (Exception e) {
            return new Object[]{false, e.getMessage()};
        }
    }

    private void logLoop() {
        long next = (System.currentTimeMillis() / LOG_MS + 1) * LOG_MS;      // 10분 단위 (xx:00, xx:10 …)
        while (true) {
            try {
                Thread.sleep(Math.max(1000, Math.min(30_000, next - System.currentTimeMillis())));
                if (System.currentTimeMillis() < next) continue;
                next = (System.currentTimeMillis() / LOG_MS + 1) * LOG_MS;
                if (!configured() || !logOn()) continue;
                uploadLog(false);
            } catch (InterruptedException e) {
                return;
            } catch (Exception ignored) {
            }
        }
    }

    private String s(String k) {
        return cfg.str("firebase", k).trim();
    }

    private String db() {
        String d = s("db_url");
        while (d.endsWith("/")) d = d.substring(0, d.length() - 1);
        if (!d.isEmpty() && !d.startsWith("http")) d = "https://" + d;
        return d;
    }

    private String mkt() {
        return Mkt.US ? "us" : "kr";
    }

    public boolean configured() {
        return !s("api_key").isEmpty() && !db().isEmpty() && !s("email").isEmpty() && !s("password").isEmpty();
    }

    // ───────── 로그인 ─────────
    private synchronized void login() throws Exception {
        if (!configured()) throw new Exception("Firebase 설정(웹 API 키 · DB 주소 · 이메일 · 비밀번호)을 먼저 넣으세요");
        if (!idToken.isEmpty() && System.currentTimeMillis() < tokenExp) return;
        Map<String, Object> body = Json.map("email", s("email"), "password", s("password"), "returnSecureToken", true);
        Net.Resp r = Net.postJson(AUTH_BASE + "/v1/accounts:signInWithPassword?key=" + Net.enc(s("api_key")), null, body);
        if (r.status != 200) {
            String err = errMsg(r);
            if (err.contains("EMAIL_NOT_FOUND") || err.contains("INVALID_LOGIN_CREDENTIALS")) {
                Net.Resp u = Net.postJson(AUTH_BASE + "/v1/accounts:signUp?key=" + Net.enc(s("api_key")), null, body);   // 처음이면 계정 만들기
                if (u.status == 200) {
                    r = u;
                    Logx.add("☁️ Firebase 계정 새로 만듦: " + s("email"));
                } else {
                    String e2 = errMsg(u);
                    throw new Exception(e2.contains("EMAIL_EXISTS") ? "비밀번호가 틀렸습니다" : explain(e2));
                }
            } else throw new Exception(explain(err));
        }
        idToken = Json.s(r.json.get("idToken"));
        uid = Json.s(r.json.get("localId"));
        long exp = (long) Json.d(r.json.get("expiresIn"), 3600);
        tokenExp = System.currentTimeMillis() + Math.max(300, exp - 120) * 1000;
        if (idToken.isEmpty() || uid.isEmpty()) throw new Exception("로그인 응답이 이상합니다");
    }

    private static String errMsg(Net.Resp r) {
        Map<String, Object> e = Json.obj(r.json.get("error"));
        String m = Json.s(e.get("message"));
        return m.isEmpty() ? "HTTP " + r.status + " " + (r.raw.length() > 150 ? r.raw.substring(0, 150) : r.raw) : m;
    }

    private static String explain(String e) {
        if (e.contains("API_KEY_INVALID") || e.contains("API key not valid")) return "웹 API 키가 올바르지 않습니다";
        if (e.contains("OPERATION_NOT_ALLOWED") || e.contains("PASSWORD_LOGIN_DISABLED")) return "Firebase 콘솔 → Authentication → 이메일/비밀번호 로그인을 켜 주세요";
        if (e.contains("WEAK_PASSWORD")) return "비밀번호는 6자 이상";
        if (e.contains("INVALID_EMAIL")) return "이메일 형식이 올바르지 않습니다";
        if (e.contains("TOO_MANY_ATTEMPTS")) return "로그인 시도가 너무 많습니다. 잠시 후 다시";
        if (e.contains("Permission denied") || e.contains("permission_denied")) return "DB 규칙에서 막혔습니다 (안내의 규칙을 붙여 넣으세요)";
        return e;
    }

    private String url(String path) {
        return db() + "/stockalert/" + uid + "/" + mkt() + path + ".json?auth=" + Net.enc(idToken);
    }

    private Object rtdb(String method, String path, Object body) throws Exception {
        login();
        Net.Resp r = Net.request(method, url(path), null, body == null ? null : Json.stringify(body), "application/json;charset=UTF-8");
        if (r.status == 401) {          // 토큰 만료 → 다시 로그인
            idToken = "";
            login();
            r = Net.request(method, url(path), null, body == null ? null : Json.stringify(body), "application/json;charset=UTF-8");
        }
        if (r.status >= 400) {
            String m = Json.s(r.json.get("error"));
            throw new Exception(explain(m.isEmpty() ? "HTTP " + r.status : m));
        }
        String raw = r.raw == null ? "" : r.raw.trim();
        return raw.isEmpty() || "null".equals(raw) ? null : Json.parse(raw);
    }

    // ───────── 백업 ─────────
    private static final String[] SECRET = {"secret", "token", "password", "appkey", "app_key", "api_key", "refresh", "pin"};

    static Object strip(Object o) {
        if (o instanceof Map) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) {
                String k = String.valueOf(e.getKey()), kl = k.toLowerCase(Locale.ROOT);
                boolean sec = false;
                for (String x : SECRET) if (kl.contains(x)) sec = true;
                if (sec || kl.equals("rest_key")) continue;
                m.put(k, strip(e.getValue()));
            }
            return m;
        }
        if (o instanceof List) {
            List<Object> l = new ArrayList<>();
            for (Object x : (List<?>) o) l.add(strip(x));
            return l;
        }
        return o;
    }

    /** Firebase 키에 못 쓰는 글자(. $ # [ ] /) 가 들어간 Map 키를 바꿈 */
    static Object safeKeys(Object o) {
        if (o instanceof Map) {
            Map<String, Object> m = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) {
                String k = String.valueOf(e.getKey());
                if (k.isEmpty()) k = "_";
                m.put(k.replaceAll("[.$#\\[\\]/]", "_"), safeKeys(e.getValue()));
            }
            return m;
        }
        if (o instanceof List) {
            List<Object> l = new ArrayList<>();
            for (Object x : (List<?>) o) l.add(safeKeys(x));
            return l;
        }
        return o;
    }

    private Map<String, Object> snapshot() {
        Map<String, Object> conf;
        synchronized (cfg.lock) {
            conf = Json.obj(Json.parse(Json.stringify(cfg.data)));
        }
        conf.remove("firebase");
        conf = Json.obj(strip(conf));
        List<Map<String, Object>> trades = tr.tradeRecords();
        double pl = 0;
        int sold = 0;
        for (Map<String, Object> m : trades) {
            double sq = Json.d(m.get("sell_qty"), 0), avg = Json.d(m.get("avg"), Json.d(m.get("ref"), 0));
            if (sq > 0 && avg > 0) {
                sold++;
                double p = Json.d(m.get("sell_amt"), 0) - avg * sq;
                m.put("pl", p);
                m.put("pl_rate", (Json.d(m.get("sell_amt"), 0) / (avg * sq) - 1) * 100);
                pl += p;
            }
        }
        double realized = pl;            // 앱이 낸 오늘 매도들의 손익 합
        Map<String, Object> det = null;
        File dh = eng.detHistDir();
        String day = Trader.today();
        if (dh != null) {
            eng.writeDetHist();
            File f = new File(dh, day + ".json");
            try {
                if (f.exists()) det = Json.obj(Json.parse(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8)));
            } catch (Exception ignored) {
            }
        }
        Map<String, Object> sv = story.snapshot();
        Map<String, Object> sum = Json.map("day", day, "saved", (double) System.currentTimeMillis(), "time", Trader.hms(),
                "trades", (double) trades.size(), "sold", (double) sold, "realized", realized,
                "stories", (double) Json.arr(sv.get("stories")).size(), "inst", (double) Json.arr(sv.get("inst")).size(),
                "dets", det == null ? 0.0 : (double) Json.arr(det.get("dets")).size(), "market", mkt(), "app", AppCore.VERSION);
        return Json.map("summary", sum, "config", conf, "story", sv, "trades", new ArrayList<Object>(trades),
                "orders", new ArrayList<Object>(tr.orderList()), "det", det);
    }

    /** 지금 백업 */
    public synchronized Object[] backup() {
        try {
            Map<String, Object> snap = snapshot();
            Map<String, Object> sum = Json.obj(snap.get("summary"));
            String day = Json.s(sum.get("day"));
            rtdb("PUT", "/days/" + day, safeKeys(snap));
            rtdb("PUT", "/index/" + day, sum);
            lastAt = System.currentTimeMillis();
            lastMsg = "☁️ 백업 완료 " + Trader.hms() + " · 매매 " + (int) Json.d(sum.get("trades"), 0) + "건 · 실현 " + Mkt.money(Json.d(sum.get("realized"), 0));
            Logx.add(lastMsg);
            return new Object[]{true, lastMsg, sum};
        } catch (Exception e) {
            lastMsg = "☁️ 백업 실패: " + e.getMessage();
            Logx.add(lastMsg, "warn");
            return new Object[]{false, lastMsg};
        }
    }

    /** 연결 시험 (로그인 + 읽기) */
    public Object[] test() {
        try {
            idToken = "";
            login();
            rtdb("GET", "/index", null);
            return new Object[]{true, "☁️ Firebase 연결 OK (" + s("email") + ")"};
        } catch (Exception e) {
            return new Object[]{false, "☁️ 연결 실패: " + e.getMessage()};
        }
    }

    /** 백업 목록 (최신순) */
    public Object[] list() {
        try {
            Map<String, Object> idx = Json.obj(rtdb("GET", "/index", null));
            List<String> days = new ArrayList<>(idx.keySet());
            Collections.sort(days, Collections.reverseOrder());
            List<Object> out = new ArrayList<>();
            for (String d : days) out.add(Json.obj(idx.get(d)));
            return new Object[]{true, "백업 " + out.size() + "일", Json.map("days", out)};
        } catch (Exception e) {
            return new Object[]{false, "☁️ 목록 실패: " + e.getMessage()};
        }
    }

    /** 하루치 백업 보기 (설정 본문은 빼고) */
    public Object[] day(String d) {
        try {
            if (!d.matches("\\d{8}")) return new Object[]{false, "날짜 형식"};
            Map<String, Object> m = Json.obj(rtdb("GET", "/days/" + d, null));
            if (m.isEmpty()) return new Object[]{false, d + " 백업이 없습니다"};
            Map<String, Object> st = Json.obj(m.get("story"));
            List<Object> stories = new ArrayList<>();
            for (Object o : Json.arr(st.get("stories"))) {
                Map<String, Object> x = Json.obj(o);
                stories.add(Json.map("id", x.get("id"), "name", x.get("name"), "enabled", x.get("enabled")));
            }
            return new Object[]{true, "", Json.map("summary", m.get("summary"), "trades", Json.arr(m.get("trades")),
                    "inst", Json.arr(st.get("inst")), "stories", stories,
                    "dets", m.get("det") == null ? 0.0 : (double) Json.arr(Json.obj(m.get("det")).get("dets")).size(),
                    "has_config", !Json.obj(m.get("config")).isEmpty())};
        } catch (Exception e) {
            return new Object[]{false, "☁️ 불러오기 실패: " + e.getMessage()};
        }
    }

    /** 불러오기: parts = config / stories / det (det = 모든 날짜의 조건검색 기록) */
    public Object[] restore(String d, List<Object> parts) {
        try {
            if (!d.matches("\\d{8}")) return new Object[]{false, "날짜 형식"};
            Map<String, Object> m = Json.obj(rtdb("GET", "/days/" + d, null));
            if (m.isEmpty()) return new Object[]{false, d + " 백업이 없습니다"};
            List<String> done = new ArrayList<>();
            if (parts.contains("config")) {
                Map<String, Object> c = Json.obj(m.get("config"));
                synchronized (cfg.lock) {
                    for (Map.Entry<String, Object> e : c.entrySet()) {
                        String k = e.getKey();
                        if (k.equals("kiwoom") || k.equals("kakao") || k.equals("firebase") || k.equals("ui")) continue;   // 키·연결 정보는 그대로
                        if (k.equals("trade")) {
                            Map<String, Object> cur = cfg.sec("trade");
                            Map<String, Object> nt = Json.obj(e.getValue());
                            Object keepStories = cur.get("stories");
                            for (Map.Entry<String, Object> t : nt.entrySet()) if (!t.getKey().equals("stories")) cur.put(t.getKey(), t.getValue());
                            cur.put("stories", keepStories);
                            continue;
                        }
                        cfg.data.put(k, e.getValue());
                    }
                    cfg.save();
                }
                done.add("설정");
            }
            if (parts.contains("stories")) {
                List<Object> ss = new ArrayList<>();
                for (Object o : Json.arr(Json.obj(m.get("story")).get("stories"))) {
                    Map<String, Object> x = new LinkedHashMap<>(Json.obj(o));
                    x.remove("step_text");
                    x.remove("active");
                    ss.add(x);
                }
                synchronized (cfg.lock) {
                    cfg.sec("trade").put("stories", ss);
                    cfg.save();
                }
                done.add("스토리 " + ss.size() + "개");
            }
            if (parts.contains("det")) {
                File dir = eng.detHistDir();
                int n = 0;
                if (dir != null) {
                    if (!dir.exists()) dir.mkdirs();
                    Map<String, Object> idx = Json.obj(rtdb("GET", "/index", null));
                    for (String day : idx.keySet()) {
                        if (day.equals(Trader.today())) continue;           // 오늘 기록은 앱이 쓰는 중
                        File f = new File(dir, day + ".json");
                        if (f.exists()) continue;
                        Object det = rtdb("GET", "/days/" + day + "/det", null);
                        if (det == null) continue;
                        try (FileOutputStream o = new FileOutputStream(f)) {
                            o.write(Json.stringify(det).getBytes(StandardCharsets.UTF_8));
                        }
                        n++;
                    }
                }
                done.add("조건검색 기록 " + n + "일");
            }
            if (done.isEmpty()) return new Object[]{false, "불러올 항목을 고르세요"};
            String msg = "☁️ 불러옴 (" + d + "): " + String.join(", ", done);
            Logx.add(msg);
            return new Object[]{true, msg};
        } catch (Exception e) {
            return new Object[]{false, "☁️ 불러오기 실패: " + e.getMessage()};
        }
    }

    public Map<String, Object> view() {
        return Json.map("on", configured(), "auto", cfg.bool("firebase", "auto"), "email", s("email"), "db_url", s("db_url"),
                "has_key", !s("api_key").isEmpty(), "has_pw", !s("password").isEmpty(), "last", lastMsg, "last_at", (double) lastAt,
                "log", logOn(), "log_last", logMsg, "log_at", (double) logAt, "log_min", (double) (LOG_MS / 60_000));
    }

    /** 자동 백업: 켜져 있으면 30분마다 (내용이 바뀌었을 때만) */
    private void autoLoop() {
        while (true) {
            try {
                Thread.sleep(60_000);
                if (!cfg.bool("firebase", "auto") || !configured()) continue;
                if (System.currentTimeMillis() - lastAt < 30 * 60_000L) continue;
                Map<String, Object> snap = snapshot();
                Map<String, Object> sum = new HashMap<>(Json.obj(snap.get("summary")));
                sum.remove("saved");
                sum.remove("time");
                String h = Integer.toHexString((Json.stringify(sum) + Json.stringify(snap.get("trades")) + Json.stringify(snap.get("story"))).hashCode());
                if (h.equals(lastHash)) {
                    lastAt = System.currentTimeMillis();
                    continue;
                }
                if ((Boolean) backup()[0]) lastHash = h;
            } catch (InterruptedException e) {
                return;
            } catch (Exception ignored) {
            }
        }
    }
}
