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
    }

    private final Engine eng;
    private final Map<String, Series> data = new ConcurrentHashMap<>();
    private final Map<String, Long> polled = new ConcurrentHashMap<>();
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
        Series se = data.get(code);
        if (se == null || !day.equals(se.day)) {
            se = new Series();
            se.day = day;
            data.put(code, se);
        }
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

    /** 화면용 {net, d1, d5, buy, sell, amt, at, candles:[[분시각, 시, 고, 저, 종]]} */
    public Map<String, Object> view(String code, int n) {
        Series se = data.get(code);
        if (se == null) return null;
        List<Object> cs = new ArrayList<>();
        double net, buy, sell, amt;
        synchronized (se) {
            if (se.pts.isEmpty()) return Json.map("net", null, "at", (double) se.at, "candles", cs);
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
        return Json.map("net", net, "d1", nz(delta(code, 1)), "d5", nz(delta(code, 5)), "buy", buy, "sell", sell, "amt", amt,
                "at", (double) se.at, "time", Reports.hms(se.at), "candles", cs);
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
