package com.stockalert.core;

import java.io.File;
import java.io.FileInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 조건검색 검출 기록 분석
 *  - det_hist/YYYYMMDD.json (Engine 이 1분마다 저장) 을 최근 N일 읽음
 *  - 조건식 '?' 분석 화면 (네트워크 조회 없이 빠르게)
 *  - 20일 엑셀 리포트 (일봉 ka10081 로 당일 종가 · 다음날 시가/종가 · 3일/5일 후 종가 수익률)
 */
public final class History {
    private final Engine eng;
    private final Account acc;
    private final Store cfg;

    public History(Engine eng, Account acc, Store cfg) {
        this.eng = eng;
        this.acc = acc;
        this.cfg = cfg;
    }

    /** 날짜(최신순) → 검출 목록 */
    LinkedHashMap<String, List<Map<String, Object>>> load(int days) {
        LinkedHashMap<String, List<Map<String, Object>>> out = new LinkedHashMap<>();
        File dir = eng.detHistDir();
        // 오늘 것은 메모리에서 최신으로
        eng.writeDetHist();
        if (dir == null || !dir.exists()) return out;
        File[] fs = dir.listFiles((x, n) -> n.matches("\\d{8}\\.json"));
        if (fs == null) return out;
        Arrays.sort(fs, (a, b) -> b.getName().compareTo(a.getName()));
        for (File f : fs) {
            if (out.size() >= days) break;
            try (FileInputStream in = new FileInputStream(f)) {
                Map<String, Object> m = Json.obj(Json.parse(Net.readAll(in)));
                List<Map<String, Object>> l = new ArrayList<>();
                for (Object o : Json.arr(m.get("dets"))) l.add(Json.obj(o));
                out.put(f.getName().substring(0, 8), l);
            } catch (Exception ignored) {
            }
        }
        return out;
    }

    static double ret(double a, double b) {
        return a > 0 && b > 0 ? (a / b - 1) * 100 : Double.NaN;
    }

    static String dfmt(String d) {
        return d.length() == 8 ? d.substring(0, 4) + "-" + d.substring(4, 6) + "-" + d.substring(6) : d;
    }

    /** 평균 · 개수 누적기 */
    static final class Acc {
        double sum;
        int n, up;

        void add(double v) {
            if (Double.isNaN(v)) return;
            sum += v;
            n++;
            if (v > 0) up++;
        }

        Object avg() {
            return n == 0 ? null : (Object) (sum / n);
        }

        Object upRate() {
            return n == 0 ? null : (Object) (up * 100.0 / n);
        }
    }

    // ───────── 조건식 '?' 분석 ─────────
    public Object[] condAnalysis(String cond) {
        if (cond == null || cond.isEmpty()) return new Object[]{false, "조건식 이름이 없습니다"};
        LinkedHashMap<String, List<Map<String, Object>>> h = load(20);
        List<Object> days = new ArrayList<>();
        int[] slots = new int[14];          // 09:00~15:30 30분 단위
        Map<String, int[]> freq = new HashMap<>();
        Map<String, String> nm = new HashMap<>();
        Acc tClose = new Acc(), tMax = new Acc();
        int total = 0;
        for (Map.Entry<String, List<Map<String, Object>>> e : h.entrySet()) {
            Acc close = new Acc(), max = new Acc(), min = new Acc();
            int n = 0;
            for (Map<String, Object> d : e.getValue()) {
                if (!cond.equals(Json.s(d.get("cond")))) continue;
                n++;
                double p0 = Json.d(d.get("p0"), 0);
                close.add(ret(Json.d(d.get("px"), 0), p0));
                max.add(ret(Json.d(d.get("hi"), 0), p0));
                min.add(ret(Json.d(d.get("lo"), 0), p0));
                tClose.add(ret(Json.d(d.get("px"), 0), p0));
                tMax.add(ret(Json.d(d.get("hi"), 0), p0));
                long first = (long) Json.d(d.get("first"), 0);
                if (first > 0) {
                    java.util.Calendar c = java.util.Calendar.getInstance(Trader.KST);
                    c.setTimeInMillis(first);
                    int mi = c.get(java.util.Calendar.HOUR_OF_DAY) * 60 + c.get(java.util.Calendar.MINUTE);
                    if (Mkt.US) slots[Math.max(0, Math.min(11, ((mi - 1200 + 1440) % 1440) / 120))]++;   // 20:00 ET 부터 2시간 단위
                    else slots[Math.max(0, Math.min(13, (mi - 540) / 30))]++;
                }
                String code = Json.s(d.get("code"));
                int[] fq = freq.get(code);
                if (fq == null) freq.put(code, fq = new int[]{0});
                fq[0]++;
                nm.put(code, Json.s(d.get("name")));
            }
            total += n;
            if (n > 0)
                days.add(Json.map("day", dfmt(e.getKey()), "count", (double) n, "avg_close", close.avg(), "up", close.upRate(),
                        "avg_max", max.avg(), "avg_min", min.avg()));
        }
        List<Map.Entry<String, int[]>> top = new ArrayList<>(freq.entrySet());
        top.sort((a, b) -> b.getValue()[0] - a.getValue()[0]);
        List<Object> tops = new ArrayList<>();
        for (int i = 0; i < top.size() && i < 10; i++)
            tops.add(Json.map("code", top.get(i).getKey(), "name", nm.get(top.get(i).getKey()), "days", (double) top.get(i).getValue()[0]));
        // 오늘 (실시간 값)
        List<Object> today = new ArrayList<>();
        for (Engine.Det d : eng.detections()) {
            if (!cond.equals(d.cond)) continue;
            double cur = eng.priceOf(d.code);
            today.add(Json.map("code", d.code, "name", eng.nameOf(d.code), "first", Reports.hms(d.first), "hits", (double) d.hits,
                    "r0", d.r0, "after", nan(ret(cur, d.p0)), "max", nan(ret(d.hi, d.p0)), "min", nan(ret(d.lo, d.p0))));
        }
        List<Object> sl = new ArrayList<>();
        for (int i = 0; i < (Mkt.US ? 12 : slots.length); i++) sl.add((double) slots[i]);
        Map<String, Object> memo = cfg.copy("memo");
        return new Object[]{true, "", Json.map("cond", cond, "days", days, "total", (double) total, "avg_close", tClose.avg(),
                "up", tClose.upRate(), "avg_max", tMax.avg(), "slots", sl, "slot_start", Mkt.US ? 1200.0 : 540.0, "slot_min", Mkt.US ? 120.0 : 30.0, "top", tops, "today", today,
                "memo", Json.s(memo.get(cond)), "hist_days", (double) h.size())};
    }

    private static Object nan(double v) {
        return Double.isNaN(v) ? null : (Object) v;
    }

    // ───────── 20일 엑셀 리포트 ─────────
    /** 일봉 (ka10081) 날짜 → {시, 고, 저, 종} */
    private TreeMap<String, double[]> daily(Engine.Rest rest, String code) {
        TreeMap<String, double[]> m = new TreeMap<>();
        try {
            Map<String, Object> r = Mkt.US ? rest.call("usa06012", "/api/us/chart",
                    Json.map("stex_tp", Mkt.ex(code), "stk_cd", code, "strt_dt", "", "upd_stkpc_tp", "1", "exrt_appl_tp", "0"))
                    : rest.call("ka10081", "/api/dostk/chart",
                    Json.map("stk_cd", code, "base_dt", Trader.today(), "upd_stkpc_tp", "1"));
            if (!"0".equals(Json.s(r.get("return_code")).trim())) return m;
            for (Object o : Json.arr(r.get(Mkt.US ? "result_list" : "stk_dt_pole_chart_qry"))) {
                Map<String, Object> x = Json.obj(o);
                String dt = Json.s(x.get("dt")).trim();
                double c = Math.abs(Account.r(x.get("cur_prc")));
                if (dt.length() != 8 || c <= 0) continue;
                m.put(dt, new double[]{Math.abs(Account.r(x.get("open_pric"))), Math.abs(Account.r(x.get("high_pric"))),
                        Math.abs(Account.r(x.get("low_pric"))), c});
                if (m.size() > 60) break;
            }
        } catch (Exception ignored) {
        }
        return m;
    }

    static Object P(double v) {
        return Double.isNaN(v) ? null : new Xlsx.Pct(v);
    }

    public Object[] report(int days) {
        try {
            LinkedHashMap<String, List<Map<String, Object>>> h = load(days);
            if (h.isEmpty()) return new Object[]{false, "저장된 검출 기록이 없습니다 (앱이 감시하는 동안 날짜별로 쌓입니다)"};
            // 자주 나온 종목부터 일봉 조회 (최대 150종목)
            Map<String, int[]> freq = new LinkedHashMap<>();
            for (List<Map<String, Object>> l : h.values())
                for (Map<String, Object> d : l) {
                    int[] f = freq.get(Json.s(d.get("code")));
                    if (f == null) freq.put(Json.s(d.get("code")), f = new int[]{0});
                    f[0]++;
                }
            List<Map.Entry<String, int[]>> fl = new ArrayList<>(freq.entrySet());
            fl.sort((a, b) -> b.getValue()[0] - a.getValue()[0]);
            Map<String, TreeMap<String, double[]>> bars = new HashMap<>();
            Engine.Rest rest = null;
            try {
                rest = acc.restForQuery();
            } catch (Exception ignored) {
            }
            if (rest != null)
                for (int i = 0; i < fl.size() && i < 150; i++) bars.put(fl.get(i).getKey(), daily(rest, fl.get(i).getKey()));

            List<Object[]> detail = new ArrayList<>();
            Map<String, Acc[]> byCond = new LinkedHashMap<>();       // 조건 → {당일종가, 장중최고, 다음날시가, 다음날종가, 3일, 5일}
            Map<String, int[]> condDays = new HashMap<>(), condCnt = new HashMap<>();
            List<Object[]> dayRows = new ArrayList<>();
            for (Map.Entry<String, List<Map<String, Object>>> e : h.entrySet()) {
                String day = e.getKey();
                Map<String, Acc[]> dc = new LinkedHashMap<>();
                Map<String, int[]> dn = new LinkedHashMap<>();
                for (Map<String, Object> d : e.getValue()) {
                    String cond = Json.s(d.get("cond")), code = Json.s(d.get("code"));
                    double p0 = Json.d(d.get("p0"), 0);
                    TreeMap<String, double[]> b = bars.get(code);
                    double close = Double.NaN, n1o = Double.NaN, n1c = Double.NaN, n3 = Double.NaN, n5 = Double.NaN;
                    if (b != null && !b.isEmpty()) {
                        double[] t0 = b.get(day);
                        if (t0 != null) close = t0[3];
                        List<double[]> after = new ArrayList<>(b.tailMap(day, false).values());
                        if (after.size() >= 1) {
                            n1o = after.get(0)[0];
                            n1c = after.get(0)[3];
                        }
                        if (after.size() >= 3) n3 = after.get(2)[3];
                        if (after.size() >= 5) n5 = after.get(4)[3];
                    }
                    if (Double.isNaN(close) && Json.d(d.get("px"), 0) > 0) close = Json.d(d.get("px"), 0);
                    double rClose = ret(close, p0), rMax = ret(Json.d(d.get("hi"), 0), p0), rMin = ret(Json.d(d.get("lo"), 0), p0);
                    double rN1o = ret(n1o, p0), rN1c = ret(n1c, p0), r3 = ret(n3, p0), r5 = ret(n5, p0);
                    detail.add(new Object[]{dfmt(day), cond, Json.s(d.get("name")), code, Reports.hms((long) Json.d(d.get("first"), 0)),
                            Json.d(d.get("hits"), 0), p0 > 0 ? new Xlsx.Won(p0, false) : null, new Xlsx.Pct(Json.d(d.get("r0"), 0)),
                            Double.isNaN(close) ? null : new Xlsx.Won(close, false), P(rClose), P(rMax), P(rMin), P(rN1o), P(rN1c), P(r3), P(r5)});
                    Acc[] a = byCond.get(cond);
                    if (a == null) byCond.put(cond, a = new Acc[]{new Acc(), new Acc(), new Acc(), new Acc(), new Acc(), new Acc(), new Acc()});
                    a[0].add(rClose);
                    a[1].add(rMax);
                    a[2].add(rN1o);
                    a[3].add(rN1c);
                    a[4].add(r3);
                    a[5].add(r5);
                    a[6].add(rMin);
                    Acc[] x = dc.get(cond);
                    if (x == null) dc.put(cond, x = new Acc[]{new Acc(), new Acc(), new Acc()});
                    x[0].add(rClose);
                    x[1].add(rMax);
                    x[2].add(rN1c);
                    int[] c1 = dn.get(cond);
                    if (c1 == null) dn.put(cond, c1 = new int[]{0});
                    c1[0]++;
                    int[] cc = condCnt.get(cond);
                    if (cc == null) condCnt.put(cond, cc = new int[]{0});
                    cc[0]++;
                }
                for (String c : dc.keySet()) {
                    int[] cd = condDays.get(c);
                    if (cd == null) condDays.put(c, cd = new int[]{0});
                    cd[0]++;
                    Acc[] x = dc.get(c);
                    dayRows.add(new Object[]{dfmt(day), c, (double) dn.get(c)[0], pv(x[0].avg()), pv(x[0].upRate()), pv(x[1].avg()), pv(x[2].avg())});
                }
            }
            List<Object[]> sum = new ArrayList<>();
            for (Map.Entry<String, Acc[]> e : byCond.entrySet()) {
                Acc[] a = e.getValue();
                int dd = condDays.get(e.getKey())[0], cnt = condCnt.get(e.getKey())[0];
                sum.add(new Object[]{e.getKey(), (double) dd, (double) cnt, Math.round(cnt * 10.0 / dd) / 10.0, pv(a[0].avg()), pv(a[0].upRate()),
                        pv(a[1].avg()), pv(a[6].avg()), pv(a[2].avg()), pv(a[3].avg()), pv(a[3].upRate()), pv(a[4].avg()), pv(a[5].avg())});
            }
            String first = new ArrayList<>(h.keySet()).get(h.size() - 1), last = h.keySet().iterator().next();
            String period = dfmt(first) + " ~ " + dfmt(last) + " (" + h.size() + "일)";
            Xlsx x = new Xlsx();
            x.sheet("조건식별 요약", "조건검색 검출 분석 · " + period, new String[]{"조건명", "검출일수", "총 검출", "하루 평균", "당일 종가 수익률(%)",
                            "당일 상승비율(%)", "검출후 최고 평균(%)", "검출후 최저 평균(%)", "다음날 시가(%)", "다음날 종가(%)", "다음날 상승비율(%)",
                            "3일 후 종가(%)", "5일 후 종가(%)"},
                    sum, new double[]{18, 8, 8, 8, 12, 11, 12, 12, 10, 10, 11, 10, 10});
            x.sheet("날짜별", "날짜 × 조건식 · " + period, new String[]{"날짜", "조건명", "검출 수", "당일 종가 수익률(%)", "상승비율(%)",
                    "검출후 최고 평균(%)", "다음날 종가(%)"}, dayRows, new double[]{11, 18, 8, 13, 10, 13, 12});
            x.sheet("검출 상세", "검출 상세 · " + period, new String[]{"날짜", "조건명", "종목명", "종목코드", "첫 검출", "검출 횟수", "검출가",
                            "검출시 등락률(%)", "당일 종가", "당일 종가 수익률(%)", "검출후 최고(%)", "검출후 최저(%)", "다음날 시가(%)",
                            "다음날 종가(%)", "3일 후 종가(%)", "5일 후 종가(%)"},
                    detail, new double[]{11, 16, 16, 9, 9, 8, 10, 11, 10, 12, 11, 11, 11, 11, 11, 11});
            List<Object[]> notes = new ArrayList<>();
            for (String[] r : new String[][]{
                    {"수익률 기준", "모두 '검출가'(그날 처음 검출됐을 때 가격) 대비 %"},
                    {"당일 종가 / 다음날 / 3일·5일 후", "키움 일봉(ka10081) — 자주 나온 150종목까지 조회, 나머지 당일 종가는 앱의 마지막 가격"},
                    {"검출후 최고/최저", "검출 뒤 앱이 받은 체결가 중 최고·최저 (앱이 감시 중이던 시간만)"},
                    {"3일·5일 후", "아직 그만큼 날짜가 지나지 않았으면 빈칸"},
                    {"오늘", "장중에 만들면 '당일 종가'는 지금 가격입니다"},
                    {"기록", "앱이 감시하는 동안 1분마다 날짜별로 저장 (최근 40일 보관). 설치 전 날짜는 없음"}})
                notes.add(new Object[]{r[0], r[1]});
            x.sheet("설명", null, new String[]{"항목", "설명"}, notes, new double[]{26, 80});
            return new Object[]{true, h.size() + "일", x.build(), "조건검색_" + h.size() + "일분석_" + Reports.today("yyyyMMdd_HHmm") + ".xlsx"};
        } catch (Exception e) {
            return new Object[]{false, "리포트 만들기 실패: " + e.getMessage()};
        }
    }

    private static Object pv(Object v) {
        return v == null ? null : new Xlsx.Pct((Double) v);
    }
}
