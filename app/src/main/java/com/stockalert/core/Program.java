package com.stockalert.core;

import com.stockalert.core.Store.Logx;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 프로그램매매 현황 (종목별)
 *  ka90008 종목시간별프로그램매매추이요청  POST /api/dostk/mrkcond  {amt_qty_tp, stk_cd, date}
 *  응답 stk_tm_prm_trde_trnsn[] {tm HHmmss, prm_buy_qty, prm_sell_qty, prm_netprps_qty(누적 순매수), prm_netprps_amt(백만원)}
 *  - 1분마다 조건검색 종목 · 프로그램 매도조건을 쓰는 보유 종목 · 스토리 종목을 조회
 *  - 누적 순매수 수량을 1분 캔들(시가=직전 분 종가, 종가=그 분 마지막 값)로 만듦
 */
public final class Program {
    public static final class Series {
        final TreeMap<Long, double[]> pts = new TreeMap<>();   // 시각 → {순매수, 매수, 매도, 순매수금액}
        volatile long at;                                       // 마지막 조회 성공 시각
        volatile String day = "";
        volatile int fails;
        final TreeMap<Long, double[]> inv = new TreeMap<>();   // 시각 → {개인, 외국인, 기관} 오늘 누적 순매수(주)
        volatile long invAt;
    }

    private final Engine eng;
    private final Map<String, Series> data = new ConcurrentHashMap<>();
    private final Map<String, Long> polled = new ConcurrentHashMap<>();
    private final Map<String, Long> invPolled = new ConcurrentHashMap<>();
    private static final long INV_MS = System.getenv("STOCK_ALERT_INV_SEC") != null ? Long.parseLong(System.getenv("STOCK_ALERT_INV_SEC")) * 1000 : 300_000;   // 시험용으로만 바꿈
    public volatile Trader trader;
    public volatile Story story;
    private volatile boolean logged = false;

    public Program(Engine eng) {
        this.eng = eng;
        Thread t = new Thread(this::loop, "program");
        t.setDaemon(true);
        t.start();
    }

    /** "+123", "-45", "--14240"(=−14,240) 모두 처리 */
    static double num(Object o) {
        String s = Json.s(o).trim();
        if (s.isEmpty()) return Double.NaN;
        boolean neg = s.contains("-");
        String d = s.replaceAll("[^0-9.]", "");
        if (d.isEmpty()) return Double.NaN;
        try {
            double v = Double.parseDouble(d);
            return neg ? -v : v;
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    private void loop() {
        while (true) {
            try {
                Thread.sleep(4000);
                if (!eng.running || !eng.connected) continue;
                if (Mkt.US) continue;            // 프로그램매매 정보는 국내 전용
                String hm = Trader.hhmm();
                if (hm.compareTo("08:59") < 0 || hm.compareTo("15:40") > 0) continue;
                long now = System.currentTimeMillis();
                int n = 0;
                for (String code : targets()) {
                    Long last = polled.get(code);
                    if (last != null && now - last < 58_000) continue;
                    if (n++ >= 12) break;                 // 4초에 최대 12종목
                    polled.put(code, now);
                    fetch(code);
                }
                // 투자자별(개인·외국인·기관) 순매수: 5분마다, 4초에 최대 2종목
                int m = 0;
                for (String code : targets()) {
                    Long last = invPolled.get(code);
                    if (last != null && now - last < INV_MS) continue;
                    if (m++ >= 2) break;
                    invPolled.put(code, now);
                    fetchInv(code);
                }
            } catch (InterruptedException e) {
                return;
            } catch (Exception ignored) {
            }
        }
    }

    /** 조회 대상: 매도조건·스토리 종목 → 관심종목 → 조건검색 종목 (최대 50) */
    Set<String> targets() {
        Set<String> s = new LinkedHashSet<>();
        Trader t = trader;
        if (t != null) s.addAll(t.progCodes());
        Story st = story;
        if (st != null) s.addAll(st.progCodes());
        s.addAll(eng.manualCodes());          // 관심종목
        s.addAll(eng.detectedCodes());        // 조건검색 종목
        List<String> l = new ArrayList<>(s);
        return new LinkedHashSet<>(l.subList(0, Math.min(50, l.size())));
    }

    private void fetch(String code) {
        Engine.Rest rest = eng.rest();
        if (rest == null) return;
        String day = Trader.today();
        Series se = series(code);
        try {
            Map<String, Object> r = rest.callAll("ka90008", "/api/dostk/mrkcond",
                    Json.map("amt_qty_tp", "1", "stk_cd", code, "date", day), "stk_tm_prm_trde_trnsn", se.pts.isEmpty() ? 4 : 1);
            if (!"0".equals(Json.s(r.get("return_code")).trim())) {
                se.fails++;
                if (se.fails == 1) Logx.add("프로그램매매 조회 실패 " + code + ": " + Json.s(r.get("return_msg")), "debug");
                return;
            }
            List<Object> rows = Json.arr(r.get("stk_tm_prm_trde_trnsn"));
            if (!logged && !rows.isEmpty()) {
                logged = true;
                Logx.add("첫 프로그램매매 응답: " + Engine.clip(Json.stringify(rows.get(0)), 220), "debug");
            }
            long open = Candles.todayAt(0, 0);
            synchronized (se) {
                for (Object o : rows) {
                    Map<String, Object> m = Json.obj(o);
                    String tm = Json.s(m.get("tm")).trim().replaceAll("[^0-9]", "");
                    if (tm.length() < 4) continue;
                    if (tm.length() == 4) tm += "00";
                    long t = open + (Long.parseLong(tm.substring(0, 2)) * 3600 + Long.parseLong(tm.substring(2, 4)) * 60
                            + Long.parseLong(tm.substring(4, 6))) * 1000L;
                    double net = num(m.get("prm_netprps_qty"));
                    if (Double.isNaN(net)) continue;
                    se.pts.put(t, new double[]{net, Math.abs(num(m.get("prm_buy_qty"))), Math.abs(num(m.get("prm_sell_qty"))), num(m.get("prm_netprps_amt"))});
                }
            }
            se.at = System.currentTimeMillis();
            se.fails = 0;
        } catch (Exception e) {
            se.fails++;
        }
        Trader t = trader;
        if (t != null) t.onProgram(code);
        Story st = story;
        if (st != null) st.onProgram(code);
    }

    private Series series(String code) {
        String day = Trader.today();
        Series se = data.get(code);
        if (se == null || !day.equals(se.day)) {
            se = new Series();
            se.day = day;
            data.put(code, se);
        }
        return se;
    }

    /**
     * 투자자별 오늘 누적 순매수 (ka10059 종목별투자자기관별요청 POST /api/dostk/stkinfo)
     * body {dt, stk_cd, amt_qty_tp:"2"(수량), trde_tp:"0"(순매수), unit_tp:"1"(1주)} → stk_invsr_orgn[] {dt, ind_invsr, frgnr_invsr, orgn}
     * 장중 값은 거래소 잠정치라 몇 번에 나눠 바뀝니다.
     */
    public void fetchInv(String code) {
        Engine.Rest rest = eng.rest();
        if (rest == null) return;
        String day = Trader.today();
        Series se = series(code);
        try {
            Map<String, Object> r = rest.call("ka10059", "/api/dostk/stkinfo",
                    Json.map("dt", day, "stk_cd", code, "amt_qty_tp", "2", "trde_tp", "0", "unit_tp", "1"));
            if (!"0".equals(Json.s(r.get("return_code")).trim())) return;
            List<Object> rows = Json.arr(r.get("stk_invsr_orgn"));
            if (!loggedInv && !rows.isEmpty()) {
                loggedInv = true;
                Logx.add("첫 투자자별 순매수 응답: " + Engine.clip(Json.stringify(rows.get(0)), 220), "debug");
            }
            for (Object o : rows) {
                Map<String, Object> m = Json.obj(o);
                String dt = Json.s(m.get("dt")).trim();
                if (!dt.isEmpty() && !day.equals(dt)) continue;          // 오늘 행만
                double ind = num(m.get("ind_invsr")), fr = num(m.get("frgnr_invsr")), org = num(m.get("orgn"));
                if (Double.isNaN(ind) && Double.isNaN(fr) && Double.isNaN(org)) continue;
                long t = System.currentTimeMillis();
                synchronized (se) {
                    se.inv.put(t / 60_000 * 60_000, new double[]{nz0(ind), nz0(fr), nz0(org)});
                }
                se.invAt = t;
                break;
            }
        } catch (Exception ignored) {
        }
    }

    private volatile boolean loggedInv = false;

    private static double nz0(double v) {
        return Double.isNaN(v) ? 0 : v;
    }

    /** 상세 화면을 열 때: 1분 넘게 지났으면 지금 다시 받기 */
    public void refreshNow(String code) {
        Series se = data.get(code);
        long now = System.currentTimeMillis();
        if (se == null || now - se.at > 60_000) {
            polled.put(code, now);
            fetch(code);
        }
        se = data.get(code);
        if (se == null || now - se.invAt > 60_000) {
            invPolled.put(code, now);
            fetchInv(code);
        }
    }

    /** 지금 누적 순매수 − N분 전 누적 순매수 (N=0 이면 지금 누적값). 자료 없거나 3분 넘게 묵었으면 NaN */
    public double delta(String code, int minutes) {
        Series se = data.get(code);
        if (se == null || System.currentTimeMillis() - se.at > 180_000) return Double.NaN;
        synchronized (se) {
            if (se.pts.isEmpty()) return Double.NaN;
            double now = se.pts.lastEntry().getValue()[0];
            if (minutes <= 0) return now;
            Map.Entry<Long, double[]> e = se.pts.floorEntry(System.currentTimeMillis() - minutes * 60_000L);
            double before = e == null ? 0 : e.getValue()[0];        // 그 전 기록이 없으면 장 시작(0) 기준
            return now - before;
        }
    }

    /** 최근 N분(0=오늘 전체) 순매수 {지금, 고점, 저점, 고점시각, 저점시각}. 자료 없거나 묵었으면 null */
    public double[] swing(String code, int minutes) {
        Series se = data.get(code);
        if (se == null || System.currentTimeMillis() - se.at > 180_000) return null;
        synchronized (se) {
            if (se.pts.isEmpty()) return null;
            Map<Long, double[]> sub = minutes > 0 ? se.pts.tailMap(System.currentTimeMillis() - minutes * 60_000L, true) : se.pts;
            if (sub.isEmpty()) return null;
            double now = se.pts.lastEntry().getValue()[0], hi = -Double.MAX_VALUE, lo = Double.MAX_VALUE;
            long ht = 0, lt = 0;
            for (Map.Entry<Long, double[]> e : sub.entrySet()) {
                double v = e.getValue()[0];
                if (v > hi) { hi = v; ht = e.getKey(); }
                if (v < lo) { lo = v; lt = e.getKey(); }
            }
            return new double[]{now, hi, lo, ht, lt};
        }
    }

    /** 화면용 {net, d1, d5, buy, sell, amt, at, candles:[[분시각, 시, 고, 저, 종]]} */
    public Map<String, Object> view(String code, int n) {
        Series se = data.get(code);
        if (se == null) return null;
        List<Object> cs = new ArrayList<>();
        double net, buy, sell, amt;
        synchronized (se) {
            if (se.pts.isEmpty()) return Json.map("net", null, "at", (double) se.at, "candles", cs, "inv", null, "inv_pts", new ArrayList<Object>());
            double[] last = se.pts.lastEntry().getValue();
            net = last[0];
            buy = last[1];
            sell = last[2];
            amt = last[3];
            // 분 캔들
            TreeMap<Long, double[]> mc = new TreeMap<>();
            double prev = Double.NaN;
            for (Map.Entry<Long, double[]> e : se.pts.entrySet()) {
                long m = e.getKey() / 60_000 * 60_000;
                double v = e.getValue()[0];
                double[] c = mc.get(m);
                if (c == null) {
                    double o = Double.isNaN(prev) ? v : prev;
                    c = new double[]{o, Math.max(o, v), Math.min(o, v), v};
                    mc.put(m, c);
                } else {
                    c[1] = Math.max(c[1], v);
                    c[2] = Math.min(c[2], v);
                    c[3] = v;
                }
                prev = v;
            }
            // 빈 분 채우기 (최근 n분)
            long lastMin = Math.max(mc.lastKey(), Math.min(System.currentTimeMillis(), Candles.todayAt(15, 30)) / 60_000 * 60_000);
            long from = lastMin - (n - 1) * 60_000L;
            Map.Entry<Long, double[]> base = mc.floorEntry(from - 1);
            double carry = base == null ? Double.NaN : base.getValue()[3];
            for (long m = Math.max(from, mc.firstKey()); m <= lastMin; m += 60_000) {
                double[] c = mc.get(m);
                if (c == null) {
                    if (Double.isNaN(carry)) continue;
                    c = new double[]{carry, carry, carry, carry};
                }
                carry = c[3];
                List<Object> row = new ArrayList<>(5);
                row.add((double) m);
                for (double x : c) row.add(x);
                cs.add(row);
            }
        }
        List<Object> ip = new ArrayList<>();
        Object invNow = null;
        synchronized (se) {
            for (Map.Entry<Long, double[]> e : se.inv.entrySet()) {
                List<Object> row = new ArrayList<>(4);
                row.add((double) e.getKey());
                for (double x : e.getValue()) row.add(x);
                ip.add(row);
            }
            if (!se.inv.isEmpty()) {
                double[] v = se.inv.lastEntry().getValue();
                invNow = Json.map("ind", v[0], "frgn", v[1], "orgn", v[2], "time", Reports.hms(se.invAt));
            }
        }
        return Json.map("net", net, "d1", nz(delta(code, 1)), "d5", nz(delta(code, 5)), "buy", buy, "sell", sell, "amt", amt,
                "at", (double) se.at, "time", Reports.hms(se.at), "candles", cs, "inv", invNow, "inv_pts", ip);
    }

    private static Object nz(double v) {
        return Double.isNaN(v) ? null : (Object) v;
    }

    /** 조건 판정: dir 1=순매수, 2=순매도 / minutes 0=누적 / qty 기준 수량 → 만족하면 설명, 아니면 null */
    public String check(String code, int dir, int minutes, double qty) {
        double d = delta(code, minutes);
        if (Double.isNaN(d)) return null;
        boolean ok = dir == 2 ? d <= -Math.max(1, qty) : d >= Math.max(1, qty);
        if (!ok) return null;
        return "프로그램 " + (minutes > 0 ? "최근 " + minutes + "분 " : "누적 ") + (d >= 0 ? "순매수 +" : "순매도 ") + q(Math.abs(d)) + "주";
    }

    static String q(double v) {
        return String.format(java.util.Locale.KOREA, "%,.0f", v);
    }

    static String condText(int dir, int minutes, double qty) {
        return "프로그램 " + (minutes > 0 ? "최근 " + minutes + "분 " : "누적 ") + (dir == 2 ? "순매도 " : "순매수 ") + q(Math.max(1, qty)) + "주 이상";
    }
}
