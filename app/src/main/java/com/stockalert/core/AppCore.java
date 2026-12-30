package com.stockalert.core;

import com.stockalert.core.Store.Logx;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** 앱 본체: 설정 + 카카오 + 엔진 + 내장 웹서버(127.0.0.1) */
public final class AppCore {
    public static final String VERSION = "4.4.0";
    public static final String BUILD_DATE = "2026-12-30";
    public final Store cfg;
    public final Kakao kakao;
    public final Engine engine;
    public final Trader trader;
    public final Account account;
    public final Stocks stocks;
    public final Reports reports;
    public final Story story;
    public final Analysis analysis;
    public final Program program;
    public final History history;
    public final Cloud cloud;
    public final Formula formula;
    private final Map<String, String> pages = new HashMap<>();
    public final Kakao.Notifier notifier;
    public final String token;          // 내장 웹서버 접근 토큰 (다른 앱의 접근 차단)
    private final String page;
    private ServerSocket server;
    private volatile boolean serving = false;

    public AppCore(File configFile, String pageHtml, Kakao.Notifier notifier) {
        Logx.setDir(new File(configFile.getAbsoluteFile().getParentFile(), "logs"));
        this.cfg = new Store(configFile);
        this.notifier = notifier;
        this.kakao = new Kakao(cfg, notifier);
        this.engine = new Engine(cfg, kakao, new File(configFile.getAbsoluteFile().getParentFile(), "watch.json"));
        this.trader = new Trader(cfg, kakao, engine, new File(configFile.getAbsoluteFile().getParentFile(), "trade.json"));
        this.account = new Account(cfg, engine);
        this.reports = new Reports(engine, trader, account);
        this.stocks = new Stocks(cfg, account, new File(configFile.getAbsoluteFile().getParentFile(), "stocks.json"));
        engine.setTrader(trader);
        this.story = new Story(cfg, engine, trader, kakao, new File(configFile.getAbsoluteFile().getParentFile(), "story.json"));
        trader.story = story;
        this.analysis = new Analysis(engine, trader, account, stocks);
        this.program = new Program(engine);
        program.trader = trader;
        program.story = story;
        trader.program = program;
        this.history = new History(engine, account, cfg);
        this.cloud = new Cloud(cfg, engine, trader, story, account);
        this.formula = new Formula(cfg, engine, account, trader);
        trader.formula = formula;
        engine.reloadCombos();
        this.page = pageHtml;
        byte[] b = new byte[18];
        new SecureRandom().nextBytes(b);
        this.token = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /** 추가 화면 (예: analysis.html) */
    public void addPage(String name, String html) {
        if (html != null) pages.put(name, html);
    }

    public boolean isServing() {
        return serving;
    }

    public int port() {
        return (int) cfg.num("ui", "port");
    }

    public String appUrl() {
        return "http://127.0.0.1:" + port() + "/?t=" + token;
    }

    /** 서버 시작 + (설정 시) 자동 감시 시작 + 상태 알림 루프 */
    public void startAll() throws IOException {
        startServer();
        Logx.add("앱 시작 v" + VERSION);
        if (cfg.bool("alerts", "autostart") && !cfg.str("kiwoom", "appkey").isEmpty()) {
            Object[] r = engine.start();
            Logx.add("자동 시작: " + r[1]);
        }
        Thread t = new Thread(() -> {
            String last = null;
            while (serving) {
                try {
                    String s = engine.summary();
                    if (!s.equals(last) && notifier != null) {
                        notifier.status(s);
                        last = s;
                    }
                    Thread.sleep(5000);
                } catch (InterruptedException e) {
                    return;
                } catch (Exception ignored) {
                }
            }
        }, "status");
        t.setDaemon(true);
        t.start();
    }

    public void stopAll() {
        engine.stop();
        serving = false;
        try {
            if (server != null) server.close();
        } catch (IOException ignored) {
        }
    }

    public synchronized void startServer() throws IOException {
        if (serving) return;
        IOException lastErr = null;
        for (int i = 0; i < 20; i++) {          // 직전 종료 직후 재시작 시 포트가 잠시 사용 중일 수 있음
            try {
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.bind(new java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), port()), 50);
                server = ss;
                lastErr = null;
                break;
            } catch (IOException e) {
                lastErr = e;
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ie) {
                    break;
                }
            }
        }
        if (lastErr != null) throw new IOException("포트 " + port() + " 를 열 수 없습니다: " + lastErr.getMessage());
        serving = true;
        Thread t = new Thread(() -> {
            while (serving) {
                try {
                    final Socket s = server.accept();
                    Thread h = new Thread(() -> handle(s), "http");
                    h.setDaemon(true);
                    h.start();
                } catch (IOException e) {
                    if (serving) Logx.add("웹서버 오류: " + e.getMessage(), "error");
                }
            }
        }, "httpd");
        t.setDaemon(true);
        t.start();
    }

    // ───────────── HTTP 처리 ─────────────
    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 16384) throw new IOException("헤더가 너무 김");
        }
        if (c < 0 && b.size() == 0) return null;
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    private static Map<String, String> query(String q) {
        Map<String, String> m = new LinkedHashMap<>();
        if (q == null || q.isEmpty()) return m;
        for (String kv : q.split("&")) {
            int e = kv.indexOf('=');
            try {
                String k = URLDecoder.decode(e >= 0 ? kv.substring(0, e) : kv, "UTF-8");
                String v = e >= 0 ? URLDecoder.decode(kv.substring(e + 1), "UTF-8") : "";
                m.put(k, v);
            } catch (Exception ignored) {
            }
        }
        return m;
    }

    private void handle(Socket s) {
        try {
            s.setSoTimeout(15000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();
            String line = readLine(in);
            if (line == null) {
                s.close();
                return;
            }
            String[] parts = line.split(" ");
            if (parts.length < 2) {
                s.close();
                return;
            }
            String method = parts[0], target = parts[1];
            Map<String, String> headers = new LinkedHashMap<>();
            String h;
            while ((h = readLine(in)) != null && !h.isEmpty()) {
                int c = h.indexOf(':');
                if (c > 0) headers.put(h.substring(0, c).trim().toLowerCase(Locale.ROOT), h.substring(c + 1).trim());
            }
            int clen = 0;
            try {
                clen = Integer.parseInt(headers.containsKey("content-length") ? headers.get("content-length") : "0");
            } catch (NumberFormatException ignored) {
            }
            byte[] body = new byte[Math.max(0, Math.min(clen, 1_000_000))];
            int got = 0;
            while (got < body.length) {
                int n = in.read(body, got, body.length - got);
                if (n < 0) break;
                got += n;
            }
            String path = target, qs = "";
            int qi = target.indexOf('?');
            if (qi >= 0) {
                path = target.substring(0, qi);
                qs = target.substring(qi + 1);
            }
            Object[] resp = route(method, path, query(qs), headers, new String(body, 0, got, StandardCharsets.UTF_8));
            int code = (Integer) resp[0];
            String ctype = (String) resp[1];
            byte[] data = resp[2] instanceof byte[] ? (byte[]) resp[2] : String.valueOf(resp[2]).getBytes(StandardCharsets.UTF_8);
            StringBuilder hb = new StringBuilder();
            hb.append("HTTP/1.1 ").append(code).append(code == 200 ? " OK" : code == 302 ? " Found" : " Error").append("\r\n");
            hb.append("Content-Type: ").append(ctype).append("\r\n");
            hb.append("Content-Length: ").append(data.length).append("\r\n");
            hb.append("Cache-Control: no-store\r\nConnection: close\r\n");
            if (resp.length > 3 && resp[3] != null) hb.append("Location: ").append(resp[3]).append("\r\n");
            if (resp.length > 4 && resp[4] != null) hb.append("Content-Disposition: ").append(resp[4]).append("\r\n");
            hb.append("\r\n");
            out.write(hb.toString().getBytes(StandardCharsets.UTF_8));
            out.write(data);
            out.flush();
        } catch (Exception e) {
            // 연결 끊김 등은 무시
        } finally {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static final String JSON = "application/json; charset=utf-8";
    static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    public static final String XLSX_MIME = XLSX;

    /** 엑셀 리포트 {ok, msg, bytes, 파일명} — kind: cond(조건검색 검출) / trades(금일 거래내역) */
    public Object[] report(String kind) {
        if ("hist".equals(kind)) return history.report(20);
        if ("fbt".equals(kind)) return formula.btExcel();
        if (kind != null && kind.startsWith("fjson")) {
            String id = kind.length() > 6 ? kind.substring(6) : "";
            Map<String, Object> ex = formula.exportJson(id);
            List<Object> fl = Json.arr(ex.get("formulas"));
            if (fl.isEmpty()) return new Object[]{false, "내보낼 조건식이 없습니다"};
            String nm = fl.size() == 1 ? Json.s(Json.obj(fl.get(0)).get("name")).replaceAll("[\\\\/:*?\"<>|\\s]+", "_") : "조건식_" + fl.size() + "개";
            return new Object[]{true, "", Json.stringify(ex).getBytes(java.nio.charset.StandardCharsets.UTF_8), nm + "_" + Trader.today() + ".json", "application/json"};
        }
        if (kind != null && kind.startsWith("fguide_")) {
            Map<String, Object> f = formula.byId(kind.substring(7));
            if (f == null) return new Object[]{false, "없는 조건식"};
            String nm = Json.s(f.get("name")).replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
            return new Object[]{true, "", ("\uFEFF" + Formula.heroGuide(f)).getBytes(java.nio.charset.StandardCharsets.UTF_8), "영웅문안내_" + nm + ".txt", "text/plain"};
        }
        if ("log".equals(kind)) {
            Logx.flush();
            java.io.File f = Logx.todayFile();
            try {
                byte[] b = f != null && f.exists() ? java.nio.file.Files.readAllBytes(f.toPath()) : new byte[0];
                byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
                byte[] out = new byte[b.length + 3];
                System.arraycopy(bom, 0, out, 0, 3);
                System.arraycopy(b, 0, out, 3, b.length);
                return new Object[]{true, "", out, "StockAlert_로그_" + Trader.today() + ".txt", "text/plain"};
            } catch (Exception e) {
                return new Object[]{false, "로그 파일 읽기 실패: " + e.getMessage()};
            }
        }
        return "trades".equals(kind) ? reports.tradeReport() : reports.condReport();
    }
    private static final String HTML = "text/html; charset=utf-8";

    private boolean authed(String given) {
        return given != null && given.equals(token);
    }

    private Object[] route(String method, String path, Map<String, String> q, Map<String, String> headers, String body) {
        if ("GET".equals(method)) {
            if ("/".equals(path) || "/index.html".equals(path)) return new Object[]{200, HTML, Mkt.US ? page.replace("<body>", "<body class=\"light us\">") : page};
            if (pages.containsKey(path.substring(1))) {
                String pg = pages.get(path.substring(1));
                return new Object[]{200, HTML, Mkt.US ? pg.replace("<body>", "<body class=\"light\">") : pg};
            }
            if (path.startsWith("/api/report/")) {
                String t = headers.get("x-pin");
                if (t == null) t = q.get("t");
                if (!authed(t)) return new Object[]{401, JSON, "{\"error\":\"PIN\"}"};
                String kd = q.get("kind");
                Object[] r = report(kd != null ? kd : path.contains("trade") ? "trades" : path.contains("hist") ? "hist" : path.contains("/log") ? "log" : path.contains("fbt") ? "fbt" : "cond");
                if (!(Boolean) r[0]) return new Object[]{500, "text/plain; charset=utf-8", String.valueOf(r[1])};
                String fn = (String) r[3];
                String enc;
                try {
                    enc = java.net.URLEncoder.encode(fn, "UTF-8").replace("+", "%20");
                } catch (Exception e) {
                    enc = "report.xlsx";
                }
                return new Object[]{200, r.length > 4 ? r[4] + "; charset=utf-8" : XLSX, r[2], null, "attachment; filename=\"report.xlsx\"; filename*=UTF-8''" + enc};
            }
            if ("/api/state".equals(path)) {
                if (!authed(headers.get("x-pin"))) return new Object[]{401, JSON, "{\"error\":\"PIN\"}"};
                return new Object[]{200, JSON, Json.stringify(state())};
            }
            if ("/kakao/login".equals(path)) {
                if (!authed(q.get("pin"))) return new Object[]{401, HTML, simplePage("앱에서 다시 '카카오 연결'을 눌러 주세요.")};
                if (cfg.str("kakao", "rest_key").isEmpty())
                    return new Object[]{400, HTML, simplePage("먼저 앱의 '설정'에서 카카오 REST API 키를 저장하세요.")};
                return new Object[]{302, HTML, "", kakao.authUrl(q.get("name"))};
            }
            if ("/kakao/callback".equals(path)) {
                if (q.containsKey("error")) {
                    String d = q.containsKey("error_description") ? q.get("error_description") : q.get("error");
                    return new Object[]{200, HTML, simplePage("카카오 동의 취소/오류: " + esc(d))};
                }
                try {
                    Map<String, Object> rc = kakao.exchange(q.get("code"), q.get("state"));
                    String nm = Json.s(rc.get("name"));
                    List<Object[]> res = kakao.sendNow("✅ 주식 알림 앱 연결 완료\n'" + nm + "' 님에게 알림이 전송됩니다.");
                    String extra = "";
                    for (Object[] r : res) if (nm.equals(r[0]) && !(Boolean) r[1]) extra = "<br><br>⚠ 테스트 전송 실패: " + esc(String.valueOf(r[2]));
                    return new Object[]{200, HTML, simplePage("✅ '" + esc(nm) + "' 카카오톡 연결 완료!<br>이제 <b>조건검색 알림 앱</b>으로 돌아가세요." + extra)};
                } catch (Exception e) {
                    return new Object[]{200, HTML, simplePage("❌ 연결 실패: " + esc(e.getMessage()))};
                }
            }
            return new Object[]{404, JSON, "{\"error\":\"not found\"}"};
        }
        if ("POST".equals(method)) {
            if (!authed(headers.get("x-pin"))) return new Object[]{401, JSON, "{\"error\":\"PIN\"}"};
            Map<String, Object> b;
            try {
                b = Json.obj(Json.parse(body.isEmpty() ? "{}" : body));
            } catch (RuntimeException e) {
                b = new LinkedHashMap<>();
            }
            Object[] r;
            try {
                r = post(path, b);
            } catch (Exception e) {
                Logx.add("요청 처리 오류: " + e, "error");
                r = new Object[]{false, String.valueOf(e.getMessage())};
            }
            Map<String, Object> out = Json.map("ok", r[0], "msg", r[1]);
            if (r.length > 2 && r[2] != null) out.put("data", r[2]);
            return new Object[]{200, JSON, Json.stringify(out)};
        }
        return new Object[]{405, JSON, "{}"};
    }

    private static String keep(Object nw, String old) {
        String n = nw == null ? "" : Json.s(nw).trim();
        return (n.isEmpty() || n.contains("•")) ? old : n;
    }

    private Object[] post(String path, Map<String, Object> b) throws Exception {
        switch (path) {
            case "/api/start": return engine.start();
            case "/api/stop": return engine.stop();
            case "/api/conditions": return engine.refreshConditions();
            case "/api/settings": {
                boolean changed;
                synchronized (cfg.lock) {
                    Map<String, Object> k = cfg.sec("kiwoom"), kk = cfg.sec("kakao");
                    String old = Json.s(k.get("appkey")) + "|" + Json.s(k.get("secretkey")) + "|" + Json.b(k.get("mock"));
                    k.put("appkey", keep(b.get("appkey"), Json.s(k.get("appkey"))));
                    k.put("secretkey", keep(b.get("secretkey"), Json.s(k.get("secretkey"))));
                    if (b.containsKey("mock")) k.put("mock", Json.b(b.get("mock")));
                    kk.put("rest_key", keep(b.get("kakao_rest_key"), Json.s(kk.get("rest_key"))));
                    kk.put("client_secret", keep(b.get("kakao_client_secret"), Json.s(kk.get("client_secret"))));
                    cfg.save();
                    changed = !old.equals(Json.s(k.get("appkey")) + "|" + Json.s(k.get("secretkey")) + "|" + Json.b(k.get("mock")));
                }
                String msg = "저장됨";
                if (changed && engine.running) {
                    engine.stop();
                    Object[] r = engine.start();
                    msg += " – 새 키움 설정으로 다시 연결합니다";
                }
                return new Object[]{true, msg};
            }
            case "/api/slots": {
                List<Object> slots = Json.arr(b.get("slots"));
                List<Object> clean = new ArrayList<>();
                for (int i = 0; i < Store.SLOT_COUNT; i++) {
                    Map<String, Object> s = i < slots.size() ? Json.obj(slots.get(i)) : new LinkedHashMap<String, Object>();
                    clean.add(Json.map("enabled", Json.b(s.get("enabled")), "seq", Json.s(s.get("seq")).trim(),
                            "name", Json.s(s.get("name")).trim(), "buy", Json.b(s.get("buy"))));
                }
                synchronized (cfg.lock) {
                    cfg.data.put("slots", clean);
                    cfg.save();
                }
                String cerr = "";
                if (b.containsKey("combos")) {
                    List<Object> cb = Json.arr(b.get("combos"));
                    List<Object> cc = new ArrayList<>();
                    Set<String> seen = new HashSet<>();
                    for (int i = 0; i < Engine.COMBO_COUNT; i++) {
                        Map<String, Object> s = i < cb.size() ? Json.obj(cb.get(i)) : new LinkedHashMap<String, Object>();
                        String ex = Json.s(s.get("expr")).trim(), nm = Json.s(s.get("name")).trim();
                        if (nm.startsWith(Engine.COMBO)) nm = nm.substring(Engine.COMBO.length()).trim();
                        boolean en = Json.b(s.get("enabled")) && !ex.isEmpty();
                        if (!ex.isEmpty()) {
                            String er = Combo.check(ex, Store.SLOT_COUNT);
                            if (er != null) {
                                cerr += " / 조합 " + (i + 1) + " 오류: " + er;
                                en = false;
                            }
                        }
                        Map<String, Object> m = Json.map("enabled", en, "expr", ex, "name", nm, "buy", Json.b(s.get("buy")));
                        if (en && !seen.add(Engine.comboName(m))) {
                            cerr += " / 조합 " + (i + 1) + ": 이름이 겹칩니다";
                            m.put("enabled", false);
                        }
                        cc.add(m);
                    }
                    synchronized (cfg.lock) {
                        cfg.data.put("combos", cc);
                        cfg.save();
                    }
                }
                engine.reloadCombos();
                Object[] r = engine.applySlots();
                return new Object[]{cerr.isEmpty(), "조건식 저장됨. " + r[1] + cerr};
            }
            case "/api/trade/settings": {
                String[] nums = {"buy_amount", "take_profit", "stop_loss", "trail_pct", "max_buys", "max_positions", "max_loss", "index_stop", "index_sell", "bear_min", "bear_cnt", "auto_pct", "auto_min", "auto_cnt", "auto_wait", "sl_confirm", "tp_bear_min",
                        "hoga_mult", "hoga_side", "hoga_act", "hoga_hold", "auto_hside", "auto_hmult",
                        "prog_on", "prog_dir", "prog_min", "prog_qty", "prog_act", "us_slip", "us_cancel_sec"};
                if (b.containsKey("us_slip") && Json.d(Json.s(b.get("us_slip")), -1) > 5) return new Object[]{false, "지정가 여유는 0~5%"};
                if (b.containsKey("us_cancel_sec") && Json.d(Json.s(b.get("us_cancel_sec")), -1) < 20) return new Object[]{false, "미체결 취소는 20초 이상"};
                if (b.containsKey("prog_min") && Json.d(Json.s(b.get("prog_min")), -1) > 120) return new Object[]{false, "프로그램 기간은 0~120분 (0=오늘 누적)"};
                if (b.containsKey("prog_qty") && Json.d(Json.s(b.get("prog_qty")).replace(",", ""), 0) < 1) return new Object[]{false, "프로그램 수량은 1주 이상"};
                if (b.containsKey("hoga_mult")) {
                    double hm = Json.d(Json.s(b.get("hoga_mult")), -1);
                    if (hm != 0 && (hm < 1 || hm > 50)) return new Object[]{false, "호가 배수는 0(끔) 또는 1~50"};
                }
                if (b.containsKey("auto_hmult")) {
                    double hm = Json.d(Json.s(b.get("auto_hmult")), -1);
                    if (hm < 1 || hm > 50) return new Object[]{false, "호가 배수는 1~50"};
                }
                if (b.containsKey("hoga_hold") && Json.d(Json.s(b.get("hoga_hold")), -1) > 60) return new Object[]{false, "호가 지속 시간은 0~60초"};
                if (b.containsKey("tp_bear_min")) {
                    int tb = (int) Json.d(Json.s(b.get("tp_bear_min")), -1);
                    if (tb != 0 && !Candles.validScope(tb)) return new Object[]{false, "익절 후 음봉 분봉은 1/3/5/10/15/30/45/60 중 하나"};
                }
                if (b.containsKey("auto_mode") && !java.util.Arrays.asList(Trader.AUTO_MODES).contains(Json.s(b.get("auto_mode"))))
                    return new Object[]{false, "자동매수 방식이 올바르지 않습니다"};
                if (b.containsKey("auto_min") && !Candles.validScope((int) Json.d(Json.s(b.get("auto_min")), 0)))
                    return new Object[]{false, "자동매수 분봉은 1/3/5/10/15/30/45/60 중 하나"};
                if (b.containsKey("auto_cnt") && (Json.d(Json.s(b.get("auto_cnt")), 0) < 1 || Json.d(Json.s(b.get("auto_cnt")), 0) > 10))
                    return new Object[]{false, "봉 개수는 1~10"};
                if (b.containsKey("auto_pct") && (Json.d(Json.s(b.get("auto_pct")), 0) <= 0 || Json.d(Json.s(b.get("auto_pct")), 0) >= 30))
                    return new Object[]{false, "하락 % 는 0~30 사이"};
                if (b.containsKey("bear_min")) {
                    int bm = (int) Json.d(Json.s(b.get("bear_min")), -1);
                    if (bm != 0 && !Candles.validScope(bm)) return new Object[]{false, "음봉 매도 분봉은 끔/1/3/5/10/15/30/45/60 중 하나"};
                }
                if (b.containsKey("bear_cnt")) {
                    int bc = (int) Json.d(Json.s(b.get("bear_cnt")), -1);
                    if (bc < 1 || bc > 10) return new Object[]{false, "음봉 개수는 1~10"};
                }
                String[] bools = {"enabled", "real_ok", "bot_only", "us_day"};
                String[] times = {"buy_start", "buy_end", "close_time"};
                synchronized (cfg.lock) {
                    Map<String, Object> tr = cfg.sec("trade");
                    String bearOld = Json.d(tr.get("bear_min"), 0) + "/" + Json.d(tr.get("bear_cnt"), 1);
                    for (String k : nums) {
                        if (!b.containsKey(k)) continue;
                        double v = Json.d(Json.s(b.get(k)).replace(",", ""), -1);
                        if (v < 0) return new Object[]{false, "'" + k + "' 값이 올바르지 않습니다"};
                        tr.put(k, v);
                    }
                    for (String k : bools) if (b.containsKey(k)) tr.put(k, Json.b(b.get(k)));
                    for (String k : times) {
                        if (!b.containsKey(k)) continue;
                        String v = Json.s(b.get(k)).trim();
                        if (!v.isEmpty() && !v.matches("([01][0-9]|2[0-3]):[0-5][0-9]")) return new Object[]{false, "시각은 09:05 형식으로 입력하세요"};
                        tr.put(k, v);
                    }
                    if (!bearOld.equals(Json.d(tr.get("bear_min"), 0) + "/" + Json.d(tr.get("bear_cnt"), 1))) tr.put("bear_at", (double) System.currentTimeMillis());
                    if (b.containsKey("auto_mode")) tr.put("auto_mode", Json.s(b.get("auto_mode")));
                    if (b.containsKey("order_type")) tr.put("order_type", "limit".equals(Json.s(b.get("order_type"))) ? "limit" : "market");
                    cfg.save();
                }
                trader.reload();
                boolean on = cfg.bool("trade", "enabled");
                if (b.containsKey("enabled") && b.size() == 1) {
                    Store.Logx.add("조건식 자동매수 " + (on ? "켜짐" : "꺼짐"));
                    kakao.push(on ? "🟢 조건식 자동매수 켜짐 " + (cfg.bool("kiwoom", "mock") ? "(모의투자)" : "(실전)") : "⚪ 조건식 자동매수 꺼짐");
                    return new Object[]{true, "조건식 자동매수 " + (on ? "ON" : "OFF")};
                }
                return new Object[]{true, "매매 설정 저장됨"};
            }
            case "/api/trade/sell": {
                int qty = (int) Json.d(Json.s(b.get("qty")).replace(",", ""), 0);
                if (qty < 0) return new Object[]{false, "수량이 올바르지 않습니다"};
                return trader.sell(Engine.cleanCode(b.get("code")), qty, qty > 0 ? "수동 부분매도" : "수동 매도", true);
            }
            case "/api/trade/sellall":
                return trader.sellAll("수동 전체 매도", true);
            case "/api/trade/buy": {
                String code = Engine.cleanCode(b.get("code"));
                if (code.isEmpty()) return new Object[]{false, "종목코드가 없습니다"};
                double amount = Json.d(Json.s(b.get("amount")).replace(",", ""), 0);
                int qty = (int) Json.d(Json.s(b.get("qty")).replace(",", ""), 0);
                boolean market = !"limit".equals(Json.s(b.get("order_type")));
                double price = Json.d(Json.s(b.get("price")).replace(",", ""), 0);
                if (amount < 0 || qty < 0 || price < 0) return new Object[]{false, "입력값이 올바르지 않습니다"};
                boolean manage = !b.containsKey("manage") || Json.b(b.get("manage"));
                return trader.manualBuy(code, engine.nameOf(code), amount, qty, market, price, manage);
            }
            case "/api/trade/ixrule":
                return trader.editRule(Json.s(b.get("op")), Json.obj(b.get("rule")));
            case "/api/trade/prog_rule":
                return trader.editProgRule(Json.s(b.get("op")), Json.obj(b.get("rule")));
            case "/api/trade/pos":
                return trader.setPos(Engine.cleanCode(b.get("code")), Json.obj(b.get("settings")), Json.b(b.get("reset")));
            case "/api/trade/resume":
                return trader.resume();
            case "/api/trade/refresh":
                trader.refreshNow();
                return new Object[]{true, "잔고 새로고침 요청"};
            case "/api/story/save": {
                Object[] r = Story.clean(Json.obj(b.get("story")));
                if (!(Boolean) r[0]) return r;
                Map<String, Object> ns = Json.obj(r[2]);
                String id = Json.s(ns.get("id"));
                synchronized (cfg.lock) {
                    Map<String, Object> tr = cfg.sec("trade");
                    List<Object> l = new ArrayList<>(Json.arr(tr.get("stories")));
                    boolean found = false;
                    for (int i = 0; i < l.size(); i++)
                        if (id.equals(Json.s(Json.obj(l.get(i)).get("id")))) {
                            l.set(i, ns);
                            found = true;
                        }
                    if (!found) {
                        if (l.size() >= 10) return new Object[]{false, "스토리는 최대 10개"};
                        l.add(ns);
                    }
                    tr.put("stories", l);
                    cfg.save();
                }
                story.reload();
                Store.Logx.add("📖 스토리 저장: " + Json.s(ns.get("name")) + (Json.b(ns.get("enabled")) ? " (켜짐)" : " (꺼짐)"));
                return new Object[]{true, "스토리 저장됨"};
            }
            case "/api/story/toggle":
            case "/api/story/delete": {
                String id = Json.s(b.get("id"));
                boolean del = path.endsWith("delete");
                String nm = "";
                synchronized (cfg.lock) {
                    Map<String, Object> tr = cfg.sec("trade");
                    List<Object> l = new ArrayList<>(Json.arr(tr.get("stories")));
                    for (int i = 0; i < l.size(); i++) {
                        Map<String, Object> m = Json.obj(l.get(i));
                        if (!id.equals(Json.s(m.get("id")))) continue;
                        nm = Json.s(m.get("name"));
                        if (del) l.remove(i);
                        else m.put("enabled", Json.b(b.get("enabled")));
                        break;
                    }
                    tr.put("stories", l);
                    cfg.save();
                }
                story.reload();
                if (nm.isEmpty()) return new Object[]{false, "스토리를 찾을 수 없습니다"};
                Store.Logx.add("📖 스토리 " + (del ? "삭제" : Json.b(b.get("enabled")) ? "켜짐" : "꺼짐") + ": " + nm);
                return new Object[]{true, del ? "스토리 삭제됨" : Json.b(b.get("enabled")) ? "스토리 켜짐" : "스토리 꺼짐"};
            }
            case "/api/story/attach":
                return story.attach(Json.s(b.get("id")), Engine.cleanCode(b.get("code")), Json.s(b.get("name")));
            case "/api/story/stop":
                return story.stop(Engine.cleanCode(b.get("code")));
            case "/api/story/clear_done":
                return story.clearDone();
            case "/api/program": {
                Map<String, Object> out = new LinkedHashMap<>();
                int n = (int) Math.max(10, Math.min(120, Json.d(b.get("n"), 30)));
                List<Object> codes = Json.arr(b.get("codes"));
                if (codes.isEmpty()) {
                    java.util.Set<String> all = new java.util.LinkedHashSet<>(engine.manualCodes());
                    all.addAll(engine.detectedCodes());
                    codes = new ArrayList<Object>(all);
                }
                if (Mkt.US) return new Object[]{true, "", Json.map("items", out, "us", true)};
                boolean detail = Json.b(b.get("detail"));
                for (Object o : codes) {
                    String c = Engine.cleanCode(o);
                    if (detail && engine.connected) program.refreshNow(c);
                    Map<String, Object> v = program.view(c, n);
                    if (v != null) out.put(c, v);
                }
                return new Object[]{true, out.size() + "종목", out};
            }
            case "/api/cond_analysis":
                return history.condAnalysis(Json.s(b.get("name")));
            case "/api/formula/catalog":
                return new Object[]{true, "", Json.map("items", Formula.catalog(), "us", Mkt.US)};
            case "/api/formula/list":
                return new Object[]{true, "", Json.map("formulas", formula.list(), "job", formula.jobView(), "connected", engine.connected)};
            case "/api/formula/check": {
                Map<String, Object> f = Json.obj(b.get("f"));
                List<Object> labels = new ArrayList<>();
                for (Object o : Json.arr(f.get("items"))) labels.add(Formula.label(Json.obj(o)));
                try {
                    formula.compile(f);
                    return new Object[]{true, "", Json.map("labels", labels, "guide", Formula.heroGuide(f))};
                } catch (Exception e) {
                    return new Object[]{false, e.getMessage(), Json.map("labels", labels)};
                }
            }
            case "/api/formula/save":
                return formula.save(Json.obj(b.get("f")));
            case "/api/formula/delete":
                return formula.delete(Json.s(b.get("id")));
            case "/api/formula/flags":
                return formula.setFlags(Json.s(b.get("id")), b);
            case "/api/formula/scan":
                return formula.scanNow(Json.obj(b.get("f")), Json.obj(b.get("universe")));
            case "/api/formula/backtest":
                return formula.backtest(Json.obj(b.get("f")), b);
            case "/api/formula/extract":
                return formula.extract(b);
            case "/api/formula/job":
                return new Object[]{true, "", formula.jobView()};
            case "/api/formula/cancel":
                return formula.cancel();
            case "/api/formula/import":
                return formula.importJson(Json.s(b.get("text")));
            case "/api/formula/export":
                return new Object[]{true, "", formula.exportJson(Json.s(b.get("id")))};
            case "/api/cloud/settings": {
                synchronized (cfg.lock) {
                    Map<String, Object> f = cfg.sec("firebase");
                    for (String k : new String[]{"db_url", "email"}) if (b.containsKey(k)) f.put(k, Json.s(b.get(k)).trim());
                    for (String k : new String[]{"api_key", "password"}) if (!Json.s(b.get(k)).trim().isEmpty()) f.put(k, Json.s(b.get(k)).trim());
                    if (b.containsKey("auto")) f.put("auto", Json.b(b.get("auto")));
                    if (b.containsKey("log")) f.put("log", Json.b(b.get("log")));
                    cfg.save();
                }
                return new Object[]{true, "☁️ Firebase 설정 저장됨"};
            }
            case "/api/watch_ui": {
                Map<String, Object> u = new LinkedHashMap<>();
                for (String k : new String[]{"order", "sort", "fold", "hand"}) if (b.get(k) != null) u.put(k, b.get(k));
                synchronized (cfg.lock) {
                    Map<String, Object> cur = Json.obj(cfg.data.get("watch_ui"));
                    if (!(cfg.data.get("watch_ui") instanceof Map)) cfg.data.put("watch_ui", cur);
                    cur.putAll(u);
                    cfg.save();
                }
                return new Object[]{true, ""};
            }
            case "/api/cloud/log":
                return cloud.uploadLog(true);
            case "/api/cloud/log_read":
                return cloud.readLog();
            case "/api/cloud/test":
                return cloud.test();
            case "/api/cloud/backup":
                return cloud.backup();
            case "/api/cloud/list":
                return cloud.list();
            case "/api/cloud/day":
                return cloud.day(Json.s(b.get("day")));
            case "/api/cloud/restore": {
                Object[] r = cloud.restore(Json.s(b.get("day")), Json.arr(b.get("parts")));
                if ((Boolean) r[0]) {
                    trader.reload();
                    story.reload();
                    if (engine.connected) engine.applyWatchlist();
                }
                return r;
            }
            case "/api/cond_memo": {
                String nm = Json.s(b.get("name")).trim();
                if (nm.isEmpty()) return new Object[]{false, "조건식 이름이 없습니다"};
                String memo = Json.s(b.get("memo"));
                if (memo.length() > 2000) memo = memo.substring(0, 2000);
                synchronized (cfg.lock) {
                    Map<String, Object> m = Json.obj(cfg.data.get("memo"));
                    if (!(cfg.data.get("memo") instanceof Map)) cfg.data.put("memo", m);
                    if (memo.trim().isEmpty()) m.remove(nm);
                    else m.put(nm, memo);
                    cfg.save();
                }
                return new Object[]{true, "조건식 메모 저장됨"};
            }
            case "/api/analysis":
                stocks.ensure(false);
                return analysis.build((int) Json.d(b.get("tic"), 1));
            case "/api/alert_log/clear":
                Logx.clearAlerts();
                return new Object[]{true, "최근 알림을 모두 지웠습니다"};
            case "/api/plan/add":
                return trader.addPlan(b);
            case "/api/plan/cancel":
                return trader.cancelPlan(Engine.cleanCode(b.get("code")));
            case "/api/stocks/search":
                return stocks.search(Json.s(b.get("q")), engine);
            case "/api/stocks/refresh": {
                String err = stocks.ensure(true);
                return err.isEmpty() ? new Object[]{true, "종목 목록 " + stocks.size() + "개 받음"} : new Object[]{false, "종목 목록 받기 실패: " + err};
            }
            case "/api/account/balance":
                return account.balance();
            case "/api/account/diary":
                return account.diary(Json.s(b.get("date")), Json.s(b.get("kind")));
            case "/api/search":
                return engine.searchOnce(Json.s(b.get("seq")));
            case "/api/watch/remove":
                return engine.removeWatch(Json.s(b.get("code")), Json.s(b.get("group")));
            case "/api/watch/clear":
                return engine.clearGroup(Json.s(b.get("group")));
            case "/api/watch/add": {
                String code = Engine.cleanCode(b.get("code"));
                if (code.isEmpty()) return new Object[]{false, "종목코드가 없습니다"};
                if (Mkt.US && b.get("ex") != null) Mkt.learn(code, Json.s(b.get("ex")));
                synchronized (cfg.lock) {
                    String wl = Json.s(cfg.data.get("watchlist")).trim();
                    if (!("," + wl.replace(" ", "") + ",").contains("," + code + ","))
                        cfg.data.put("watchlist", wl.isEmpty() ? code : wl + ", " + code);
                    cfg.save();
                }
                engine.applyWatchlist();
                return new Object[]{true, engine.nameOf(code) + " 관심종목에 추가"};
            }
            case "/api/stock_alert":
            case "/api/index_alert": {
                boolean isIx = path.equals("/api/index_alert");
                String code = isIx ? Json.s(b.get("code")).trim() : Engine.cleanCode(b.get("code"));
                if (code.isEmpty()) return new Object[]{false, "코드가 없습니다"};
                String secName = isIx ? "index_alerts" : "stock_alerts";
                synchronized (cfg.lock) {
                    Map<String, Object> sec = cfg.sec(secName);
                    if (Json.b(b.get("reset")) && !isIx) {
                        sec.remove(code);
                    } else {
                        Map<String, Object> in = Json.obj(b.get("settings"));
                        Map<String, Object> o = new LinkedHashMap<>();
                        String[] keys = isIx ? new String[]{"step", "surge_pct", "surge_min", "price_up", "price_dn"}
                                : new String[]{"day_step", "entry_step", "surge_pct", "surge_min", "price_up", "price_dn"};
                        for (String k : keys) {
                            Object v = in.get(k);
                            String t = v == null ? "" : Json.s(v).replace(",", "").trim();
                            if (t.isEmpty()) {
                                if (isIx) o.put(k, 0.0);
                                continue;
                            }
                            double d = Json.d(t, -1);
                            if (d < 0) return new Object[]{false, "'" + k + "' 값이 올바르지 않습니다"};
                            o.put(k, d);
                        }
                        if (isIx) o.put("enabled", !in.containsKey("enabled") || Json.b(in.get("enabled")));
                        else o.put("mute", Json.b(in.get("mute")));
                        sec.put(code, o);
                    }
                    cfg.save();
                }
                engine.resetStock(code);
                return new Object[]{true, engine.nameOf(code) + " 알림 설정 저장됨"};
            }
            case "/api/watchlist": {
                synchronized (cfg.lock) {
                    cfg.data.put("watchlist", Json.s(b.get("text")));
                    cfg.save();
                }
                if (engine.connected) return engine.applyWatchlist();
                return new Object[]{true, "저장됨 (감시 시작 시 적용)"};
            }
            case "/api/alerts": {
                String[] bools = {"on_enter", "on_exit", "keep_after_exit", "quiet", "phone_notify", "kakao_notify", "autostart"};
                String[] nums = {"day_step", "entry_step", "surge_pct", "surge_min", "index_step", "cooldown_min", "max_watch", "scan_min"};
                synchronized (cfg.lock) {
                    Map<String, Object> a = cfg.sec("alerts");
                    for (String k : bools) if (b.containsKey(k)) a.put(k, Json.b(b.get(k)));
                    for (String k : nums) {
                        if (!b.containsKey(k)) continue;
                        double v = Json.d(b.get(k), -1);
                        if (v < 0) return new Object[]{false, "'" + k + "' 값이 올바르지 않습니다"};
                        a.put(k, v);
                    }
                    a.put("max_watch", (double) Math.max(1, Math.min(200, (int) Json.d(a.get("max_watch"), 100))));
                    cfg.save();
                }
                engine.resetLevels();
                if (b.containsKey("scan_min")) {
                    int sm = engine.scanMin();
                    String mode = sm > 0 ? sm + "분 주기 검색" : "실시간";
                    if (engine.connected) engine.applySlots();
                    return new Object[]{true, "조건검색 방식: " + mode};
                }
                return new Object[]{true, "알림 설정 저장됨"};
            }
            case "/api/myip": {
                engine.publicIp = Net.publicIp();
                return engine.publicIp.isEmpty()
                        ? new Object[]{false, "IP 를 확인할 수 없습니다 (인터넷 연결 확인)"}
                        : new Object[]{true, "현재 공인 IP: " + engine.publicIp + " → 키움 포털 '계좌 App Key 관리'에 등록하세요"};
            }
            case "/api/phone/test": {
                if (notifier == null) return new Object[]{false, "폰 알림을 사용할 수 없습니다"};
                notifier.alert("🔔 폰 알림 테스트\n알림이 보이면 정상입니다");
                return new Object[]{true, "폰 알림을 보냈습니다"};
            }
            case "/api/kakao/test": {
                List<Object[]> res = kakao.sendNow("✅ 테스트 알림입니다 (조건검색 알림 앱)");
                boolean all = true;
                StringBuilder sb = new StringBuilder();
                for (Object[] r : res) {
                    all &= (Boolean) r[1];
                    if (sb.length() > 0) sb.append(" / ");
                    sb.append(r[0]).append(": ").append(r[2]);
                }
                return new Object[]{all, sb.toString()};
            }
            case "/api/kakao/remove": {
                String name = Json.s(b.get("name"));
                synchronized (cfg.lock) {
                    List<Object> keepL = new ArrayList<>();
                    for (Object o : Json.arr(cfg.sec("kakao").get("recipients")))
                        if (!Json.s(Json.obj(o).get("name")).equals(name)) keepL.add(o);
                    cfg.sec("kakao").put("recipients", keepL);
                    cfg.save();
                }
                return new Object[]{true, "'" + name + "' 삭제"};
            }
            default:
                return new Object[]{false, "알 수 없는 요청"};
        }
    }

    private static String mask(String s) {
        if (s == null || s.isEmpty()) return "";
        return s.length() > 6 ? s.substring(0, 4) + "••••••••" : "••••••";
    }

    public Map<String, Object> state() {
        Map<String, Object> s = engine.snapshot();
        Map<String, Object> k = cfg.copy("kiwoom"), kk = cfg.copy("kakao");
        List<Object> recips = new ArrayList<>();
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.KOREA);
        for (Object o : Json.arr(kk.get("recipients"))) {
            Map<String, Object> r = Json.obj(o);
            String scope = Json.s(r.get("scope"));
            recips.add(Json.map("name", Json.s(r.get("name")),
                    "ok_until", f.format(new Date((long) (Json.d(r.get("refresh_expires_at"), 0) * 1000))),
                    "scope_ok", scope.isEmpty() || scope.contains("talk_message")));
        }
        synchronized (cfg.lock) {
            s.put("slots", Json.copy(cfg.data.get("slots")));
            s.put("combos", Json.copy(cfg.data.get("combos")));
            s.put("watch_ui", Json.copy(cfg.data.get("watch_ui")));
            s.put("watchlist", Json.s(cfg.data.get("watchlist")));
        }
        s.put("version", VERSION);
        s.put("market", Mkt.US ? "US" : "KR");
        s.put("mkt", Json.map("us", Mkt.US, "session", Mkt.session(), "session_name", Mkt.sessionName(Mkt.session()),
                "local", Mkt.hhmm(), "kst", Mkt.kst(new Date()), "day", Mkt.day(),
                "open_kst", Mkt.etToKst(Mkt.US ? Mkt.REG_ST : "09:00"), "day_kst", Mkt.US ? Mkt.etToKst(Mkt.DAY_ST) + "~" + Mkt.etToKst(Mkt.DAY_EN) : ""));
        s.put("build_date", BUILD_DATE);
        s.put("alerts", cfg.copy("alerts"));
        s.put("trade", trader.snapshot());
        s.put("story", story.snapshot());
        s.put("cloud", cloud.view());
        s.put("formulas", formula.list());
        s.put("trade_cfg", cfg.copy("trade"));
        s.put("stock_alerts", cfg.copy("stock_alerts"));
        s.put("index_alerts", cfg.copy("index_alerts"));
        s.put("logs", Logx.lines(150));
        s.put("settings", Json.map("appkey", mask(Json.s(k.get("appkey"))), "secretkey", mask(Json.s(k.get("secretkey"))),
                "mock", Json.b(k.get("mock")), "kakao_rest_key", mask(Json.s(kk.get("rest_key"))),
                "kakao_client_secret", mask(Json.s(kk.get("client_secret"))), "port", port()));
        s.put("recipients", recips);
        s.put("redirect_uri", kakao.redirectUri());
        s.put("phone_api", notifier != null);
        s.put("public_ip", engine.publicIp);
        return s;
    }

    static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }

    static String simplePage(String msg) {
        return "<!doctype html><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>"
                + "<body style='font-family:sans-serif;padding:32px;line-height:1.6;" + (Mkt.US ? "background:#f5f7fb;color:#1a2233" : "background:#0f1420;color:#e8ecf4") + "'>"
                + "<p style='font-size:18px'>" + msg + "</p></body>";
    }
}
