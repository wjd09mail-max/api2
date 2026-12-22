package com.stockalert.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 📈 매수 종목 vs 지수 오버랩 분석
 * 각 종목을 '매수 시점 = 0분, 매수가 = 0%' 로 맞추고, 그 종목이 속한 시장 지수(코스피 001 / 코스닥 101)를
 * 같은 시점부터 0% 로 맞춰 함께 그립니다.
 *  - 종목 분봉: ka10080 (POST /api/dostk/chart)
 *  - 지수 분봉: ka20005 업종분봉조회요청 (POST /api/dostk/chart, inds_cd 001/101) — 안 되면 앱이 받은 실시간 지수(1분 기록)
 */
public final class Analysis {
    private final Engine eng;
    private final Trader tr;
    private final Account acc;
    private final Stocks stocks;
    private final Map<String, Object[]> cache = new HashMap<>();   // key → {시각, TreeMap}

    public Analysis(Engine eng, Trader tr, Account acc, Stocks stocks) {
        this.eng = eng;
        this.tr = tr;
        this.acc = acc;
        this.stocks = stocks;
    }

    /** 분봉 리스트 → (시각 ms → 종가) */
    static TreeMap<Long, Double> series(List<Object> raw) {
        TreeMap<Long, Double> m = new TreeMap<>();
        for (Object o : raw) {
            Map<String, Object> x = Json.obj(o);
            String ts = Json.s(x.get("cntr_tm")).trim();
            if (ts.isEmpty()) ts = Json.s(x.get("dt")).trim();
            if (ts.length() == 8) ts += "153000";
            long t = Mkt.US ? Candles.parse(ts, Candles.US_BAR_TZ == null ? Mkt.ET : Candles.US_BAR_TZ) : Candles.parse(ts);
            double v = Math.abs(Account.r(x.get("cur_prc")));
            if (t > 0 && v > 0) m.put(t, v);
        }
        return m;
    }

    @SuppressWarnings("unchecked")
    private TreeMap<Long, Double> fetch(String key, String api, Map<String, Object> body, String[] listKeys) {
        long now = System.currentTimeMillis();
        synchronized (cache) {
            Object[] c = cache.get(key);
            if (c != null && now - (Long) c[0] < 30_000) return (TreeMap<Long, Double>) c[1];
        }
        TreeMap<Long, Double> m = new TreeMap<>();
        try {
            Engine.Rest rest = acc.restForQuery();
            Map<String, Object> r = Mkt.US ? Candles.usMin(rest, Json.s(body.get("stk_cd")), (int) Json.d(body.get("tic_scope"), 1))
                    : rest.call(api, "/api/dostk/chart", body);
            if ("0".equals(Json.s(r.get("return_code")).trim())) {
                List<Object> raw = null;
                for (String k : listKeys) if (r.get(k) instanceof List) raw = Json.arr(r.get(k));
                if (raw == null) for (Object v : r.values()) if (v instanceof List) raw = Json.arr(v);
                if (raw != null) m = series(raw);
            }
        } catch (Exception ignored) {
        }
        synchronized (cache) {
            cache.put(key, new Object[]{now, m});
        }
        return m;
    }

    private static Double at(TreeMap<Long, Double> s, long t) {
        Map.Entry<Long, Double> e = s.floorEntry(t);
        if (e == null) e = s.ceilingEntry(t);
        return e == null ? null : e.getValue();
    }

    public Object[] build(int tic) {
        if (!Candles.validScope(tic)) tic = 1;
        long now = System.currentTimeMillis(), open = Mkt.US ? Candles.todayAt(9, 30) : Candles.todayAt(9, 0);
        if (Mkt.US && now < open) open -= 86400_000L;
        List<Map<String, Object>> items = new ArrayList<>();
        Map<String, Map<String, Object>> byCode = new LinkedHashMap<>();
        for (Map<String, Object> r : tr.tradeRecords()) {
            String c = Json.s(r.get("code"));
            if (c.isEmpty() || Json.d(r.get("buy_ms"), 0) <= 0) continue;
            byCode.put(c, r);
        }
        // 이전에 사서 들고 있는 종목 (오늘 매수 기록 없음) → 오늘 09:00 부터
        for (Map<String, Object> p : tr.positionsBrief()) {
            String c = Json.s(p.get("code"));
            if (byCode.containsKey(c)) continue;
            byCode.put(c, Json.map("code", c, "name", Json.s(p.get("name")), "cond", "(이전 매수 · 보유 중)", "buy_ms", (double) open,
                    "ref", Json.d(p.get("avg"), 0), "avg", Json.d(p.get("avg"), 0), "open", true, "carry", true));
        }
        Map<String, TreeMap<Long, Double>> ix = new HashMap<>();
        Map<String, String> ixSrc = new HashMap<>();
        String[][] ixs = Mkt.US ? new String[][]{{"SPY", "S&P500"}, {"QQQ", "나스닥100"}} : new String[][]{{"001", "코스피"}, {"101", "코스닥"}};
        for (String[] k : ixs) {
            TreeMap<Long, Double> s = Mkt.US ? fetch("ix|" + k[0] + "|" + tic, "usa06011", Json.map("stk_cd", k[0], "tic_scope", String.valueOf(tic)), new String[]{"result_list"})
                    : fetch("ix|" + k[0] + "|" + tic, "ka20005", Json.map("inds_cd", k[0], "tic_scope", String.valueOf(tic)),
                    new String[]{"inds_min_pole_qry", "inds_dt_pole_qry"});
            boolean today = !s.isEmpty() && s.lastKey() >= open - 3600_000L;
            if (!today) {
                s = eng.indexHistory(k[0]);
                ixSrc.put(k[0], s.isEmpty() ? "없음" : "앱 실시간 기록");
            } else ixSrc.put(k[0], Mkt.US ? "키움 " + k[0] + " 분봉" : "키움 지수분봉");
            ix.put(k[0], s);
        }
        int n = 0;
        for (Map<String, Object> r : byCode.values()) {
            if (n++ >= 20) break;
            String code = Json.s(r.get("code"));
            String name = Json.s(r.get("name"));
            if (name.isEmpty() || name.equals(code)) name = eng.nameOf(code);
            long buyMs = (long) Json.d(r.get("buy_ms"), open);
            long sellMs = (long) Json.d(r.get("sell_ms"), 0);
            boolean held = Json.b(r.get("open"));
            double buyPx = Json.d(r.get("avg"), 0);
            if (buyPx <= 0) buyPx = Json.d(r.get("ref"), 0);
            String mk = stocks.marketOf(code);
            String ixCode = Mkt.US ? ("ND".equals(Mkt.ex(code)) ? "QQQ" : "SPY") : "코스닥".equals(mk) ? "101" : "001";
            if (Mkt.US && mk.isEmpty()) mk = Mkt.exName(Mkt.ex(code));
            TreeMap<Long, Double> st = fetch("st|" + code + "|" + tic, "ka10080",
                    Json.map("stk_cd", code, "tic_scope", String.valueOf(tic), "upd_stkpc_tp", "1"), new String[]{"stk_min_pole_chart_qry"});
            TreeMap<Long, Double> is = ix.get(ixCode);
            long from = buyMs - tic * 60_000L;
            List<Object> sp = new ArrayList<>(), ip = new ArrayList<>();
            if (buyPx <= 0) {
                Double v = at(st, buyMs);
                buyPx = v == null ? 0 : v;
            }
            Double ib = at(is, buyMs);
            double hi = -1e9, lo = 1e9, lastS = 0, lastI = 0;
            boolean anyS = false, anyI = false;
            sp.add(pt(0, 0));
            if (ib != null) ip.add(pt(0, 0));
            if (buyPx > 0) for (Map.Entry<Long, Double> e : st.tailMap(from, false).entrySet()) {
                if (e.getKey() > now + 60_000) break;
                double x = Math.max(0, (e.getKey() - buyMs) / 60_000.0), y = (e.getValue() / buyPx - 1) * 100;
                sp.add(pt(x, y));
                hi = Math.max(hi, y);
                lo = Math.min(lo, y);
                lastS = y;
                anyS = true;
            }
            if (ib != null && ib > 0) for (Map.Entry<Long, Double> e : is.tailMap(from, false).entrySet()) {
                if (e.getKey() > now + 60_000) break;
                double x = Math.max(0, (e.getKey() - buyMs) / 60_000.0), y = (e.getValue() / ib - 1) * 100;
                ip.add(pt(x, y));
                lastI = y;
                anyI = true;
            }
            // 매도 시점 값
            Double sellS = null, sellI = null;
            if (sellMs > 0 && !held) {
                Double v = at(st, sellMs), w = at(is, sellMs);
                if (v != null && buyPx > 0) sellS = (v / buyPx - 1) * 100;
                if (w != null && ib != null && ib > 0) sellI = (w / ib - 1) * 100;
            }
            items.add(Json.map("code", code, "name", name, "market", mk.isEmpty() ? (Mkt.US ? "" : "코스피?") : mk, "ix", ixCode,
                    "cond", Json.s(r.get("cond")), "buy_t", Reports.hms(buyMs), "sell_t", sellMs > 0 ? Reports.hms(sellMs) : "",
                    "held", held, "carry", Json.b(r.get("carry")), "buy_px", buyPx,
                    "stock", sp, "index", ip, "sell_x", sellMs > 0 && !held ? (sellMs - buyMs) / 60_000.0 : -1.0,
                    "last_s", anyS ? lastS : null, "last_i", anyI ? lastI : null, "hi", anyS ? hi : null, "lo", anyS ? lo : null,
                    "sell_s", sellS, "sell_i", sellI, "bars", (double) (sp.size() - 1)));
        }
        return new Object[]{true, items.size() + "종목", Json.map("items", items, "tic", (double) tic, "time", Trader.hms(),
                "ix_src", ixSrc, "date", Trader.fmt("yyyy-MM-dd"), "us", Mkt.US, "ix_names", ixNames(ixs))};
    }

    private static Map<String, Object> ixNames(String[][] ixs) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (String[] k : ixs) m.put(k[0], k[1]);
        return m;
    }

    private static List<Object> pt(double x, double y) {
        List<Object> l = new ArrayList<>(2);
        l.add(Math.round(x * 100) / 100.0);
        l.add(Math.round(y * 100) / 100.0);
        return l;
    }
}
