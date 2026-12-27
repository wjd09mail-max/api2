package com.stockalert.core;

import com.stockalert.core.Store.Logx;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 🛠 조건식 만들기 — 키움 영웅문 조건검색과 같은 방식(항목 A·B·C… + 조합식)으로 조건식을 만들고
 *  ① 기간 검증(백테스트) ② 선택 종목 공통 조건 추출 ③ 앱이 직접 실시간 검색(조건 슬롯처럼) ④ 파일·영웅문 안내 내보내기
 *
 * 키움 REST API 에는 영웅문 조건식을 저장하는 기능이 없어서, 앱이 키움 일봉(ka10081)·분봉(ka10080) 시세로 직접 계산한다.
 * 설정: cfg "formulas" = [{id,name,tf:"d"|"m",tic,items:[{id,t,p:{},ago}],expr,live,buy,universe:{kind,n,codes},interval,memo}]
 */
public final class Formula {
    private final Store cfg;
    private final Engine eng;
    private final Account acc;
    private final Trader tr;

    public Formula(Store cfg, Engine eng, Account acc, Trader tr) {
        this.cfg = cfg;
        this.eng = eng;
        this.acc = acc;
        this.tr = tr;
        Thread t = new Thread(this::liveLoop, "formula-live");
        t.setDaemon(true);
        t.start();
    }

    // ═════════════════ 항목 카탈로그 (영웅문 방식 + 설명) ═════════════════
    static Map<String, Object> P(String k, String label, Object def) {
        return Json.map("k", k, "label", label, "type", "num", "def", def);
    }

    static Map<String, Object> S(String k, String label, Object def, String... opts) {
        List<Object> o = new ArrayList<>();
        for (String x : opts) {
            int i = x.indexOf('=');
            o.add(Arrays.asList((Object) x.substring(0, i), x.substring(i + 1)));
        }
        return Json.map("k", k, "label", label, "type", "sel", "def", def, "opts", o);
    }

    static Map<String, Object> I(String t, String cat, String name, String desc, String hero, Object... params) {
        return Json.map("t", t, "cat", cat, "name", name, "desc", desc, "hero", hero, "params", new ArrayList<>(Arrays.asList(params)));
    }

    public static List<Object> catalog() {
        List<Object> c = new ArrayList<>();
        c.add(I("price", "시세", "주가범위", "현재가(종가)가 정한 가격 범위 안인 종목. 동전주·초고가주를 걸러낼 때 씁니다. 비운 칸은 제한 없음.",
                "주가범위", P("min", "최소 가격", ""), P("max", "최대 가격", "")));
        c.add(I("chg", "시세", "주가등락률", "n봉 전 종가 대비 지금 종가의 등락률(%). 1봉 = 전일 대비, 5봉 = 일주일 전 대비. 범위로 지정합니다.",
                "주가등락률", P("n", "기간(봉)", 1), P("min", "최소 %", ""), P("max", "최대 %", "")));
        c.add(I("hi", "시세", "신고가", "이번 봉이 최근 n봉 중 가장 높은 값(종가 또는 고가)을 기록. 20=한 달, 60=석 달, 250≈52주 신고가.",
                "신고가", P("n", "기간(봉)", 60), S("by", "기준", "close", "close=종가", "high=고가")));
        c.add(I("lo", "시세", "신저가", "이번 봉이 최근 n봉 중 가장 낮은 값(종가 또는 저가)을 기록. 바닥권 종목 찾기.",
                "신저가", P("n", "기간(봉)", 60), S("by", "기준", "close", "close=종가", "low=저가")));
        c.add(I("vol", "거래량", "거래량", "이번 봉 거래량(주)이 범위 안. 거래가 거의 없는 종목을 뺄 때 씁니다.",
                "거래량", P("min", "최소(주)", 100000), P("max", "최대(주)", "")));
        c.add(I("amt", "거래량", "거래대금", "이번 봉 거래대금(억원)이 범위 안. 거래대금이 커야 체결이 잘 되고 세력·관심이 붙은 종목입니다.",
                "거래대금", P("min", "최소(억)", 50), P("max", "최대(억)", "")));
        c.add(I("volr", "거래량", "거래량 급증", "이번 봉 거래량이 직전 n봉 평균 거래량의 k배 이상. 급등주의 첫 신호로 가장 많이 씁니다.",
                "거래량비율 (또는 '거래량급증')", P("n", "평균 기간(봉)", 20), P("k", "몇 배 이상", 2)));
        c.add(I("ma_arr", "이동평균", "이동평균 배열", "정배열 = 짧은 이평이 긴 이평보다 위(예: 5 > 20 > 60) → 상승 추세. 역배열은 반대(하락 추세). 0이면 안 씀.",
                "이동평균배열 (또는 '정배열')", P("p1", "이평1", 5), P("p2", "이평2", 20), P("p3", "이평3", 60), P("p4", "이평4", 0),
                S("dir", "배열", "up", "up=정배열", "down=역배열")));
        c.add(I("ma_x", "이동평균", "이동평균 돌파 (골든/데드크로스)", "단기 이평이 장기 이평을 아래→위로 뚫으면 골든크로스(매수 신호), 위→아래면 데드크로스. 최근 w봉 안에 일어났는지 봅니다.",
                "이동평균돌파 (또는 '골든크로스')", P("a", "단기 이평", 5), P("b", "장기 이평", 20), S("dir", "방향", "up", "up=상향 돌파(골든)", "down=하향 돌파(데드)"),
                P("w", "최근 몇 봉 안", 1)));
        c.add(I("ma_pos", "이동평균", "주가와 이평선", "종가가 n일 이동평균선 위(또는 아래)에 있는지. ‘이번 봉 돌파’를 고르면 전 봉은 반대편, 이번 봉에 넘어선 경우만.",
                "주가이동평균 (또는 '주가와이평')", P("n", "이평 기간", 20), S("pos", "위치", "above", "above=이평 위", "below=이평 아래",
                        "cross_up=이번 봉 상향 돌파", "cross_dn=이번 봉 하향 이탈")));
        c.add(I("ma_gap", "이동평균", "이격도", "종가 ÷ n일 이평 × 100. 100 = 이평과 같음, 105 = 이평보다 5% 위. 눌림(98~102)이나 과열(115 이상) 찾기.",
                "이격도", P("n", "이평 기간", 20), P("min", "최소", 98), P("max", "최대", 105)));
        c.add(I("candle", "패턴", "봉 형태 (양봉·음봉·장대)", "양봉 = 종가>시가, 음봉 = 종가<시가, 도지 = 몸통이 아주 작음. 몸통 크기(시가 대비 %)로 장대양봉을 찾습니다.",
                "양봉 / 음봉 / 장대양봉", S("kind", "봉", "bull", "bull=양봉", "bear=음봉", "doji=도지(십자)"), P("min", "몸통 최소 %", ""), P("max", "몸통 최대 %", "")));
        c.add(I("seq", "패턴", "연속 봉", "n봉 연속 양봉(또는 음봉, 종가 상승, 종가 하락). 추세가 이어지는 종목.",
                "연속봉 (또는 '연속상승')", S("kind", "종류", "bull", "bull=연속 양봉", "bear=연속 음봉", "up=연속 종가 상승", "down=연속 종가 하락"), P("n", "몇 봉", 3)));
        c.add(I("gap", "패턴", "갭 상승·하락", "갭상승 = 시가가 전 봉 고가보다 위에서 시작, 갭하락 = 전 봉 저가보다 아래. 최소 몇 % 벌어졌는지.",
                "갭상승 (또는 '시가갭')", S("dir", "방향", "up", "up=갭상승", "down=갭하락"), P("min", "최소 %", 1)));
        c.add(I("rsi", "보조지표", "RSI", "최근 n봉 동안 오른 힘의 비율(0~100). 30 아래 = 과매도(반등 기대), 70 위 = 과매수. ‘상향 돌파’는 기준선을 아래→위로 넘은 봉.",
                "RSI", P("n", "기간", 14), S("mode", "방식", "range", "range=범위", "up=기준선 상향 돌파", "down=기준선 하향 이탈"),
                P("min", "최소", 30), P("max", "최대", 70), P("lvl", "기준선", 30)));
        c.add(I("macd", "보조지표", "MACD", "단기(12)·장기(26) 지수이평의 차이(MACD)와 그 9봉 평균(시그널). MACD가 시그널을 위로 뚫으면 매수 신호, 0선 위면 상승 추세.",
                "MACD", P("f", "단기", 12), P("s", "장기", 26), P("g", "시그널", 9),
                S("mode", "방식", "sig_up", "sig_up=시그널 상향 돌파", "sig_dn=시그널 하향 돌파", "above0=MACD 0 위", "below0=MACD 0 아래", "zero_up=0선 상향 돌파"),
                P("w", "최근 몇 봉 안", 1)));
        c.add(I("stoch", "보조지표", "스토캐스틱 슬로우", "%K = 최근 n봉 고저 범위에서 종가 위치(0~100), %D = %K 평균. 20 아래 과매도, 80 위 과매수, %K가 %D를 위로 뚫으면 골든크로스.",
                "Stochastic Slow (스토캐스틱)", P("n", "기간", 12), P("k", "%K", 5), P("d", "%D", 3),
                S("mode", "방식", "range", "range=%K 범위", "gc=골든크로스", "dc=데드크로스"), P("min", "최소", 0), P("max", "최대", 20)));
        c.add(I("bb", "보조지표", "볼린저밴드", "n봉 이평 ± k표준편차 띠. 상단 돌파 = 강한 상승, 하단 이탈 = 과매도, 밴드폭(%)이 좁으면 큰 움직임 직전(수축).",
                "Bollinger Band (볼린저밴드)", P("n", "기간", 20), P("k", "표준편차 배수", 2),
                S("mode", "방식", "up_break", "up_break=상단 돌파", "lo_break=하단 이탈", "above_mid=중심선 위", "width_le=밴드폭 x% 이하"), P("width", "밴드폭 %", 10)));
        if (!Mkt.US) {
            c.add(I("mcap", "재무", "시가총액", "시가총액(억원) 범위. 키움 종목정보의 ‘지금’ 값이라 기간 검증 때도 지금 시가총액으로 봅니다.",
                    "시가총액", P("min", "최소(억)", 1000), P("max", "최대(억)", "")));
            c.add(I("per", "재무", "PER", "주가수익비율 범위. 키움 종목정보의 지금 값(주 1회 갱신)이라 검증 때도 지금 값으로 봅니다.",
                    "PER", P("min", "최소", 0), P("max", "최대", 20)));
        }
        return c;
    }

    static Map<String, Object> cat(String t) {
        for (Object o : catalog()) if (t.equals(Json.s(Json.obj(o).get("t")))) return Json.obj(o);
        return null;
    }

    // ═════════════════ 봉 데이터 ═════════════════
    static final class Bars {
        String code, name = "";
        String[] d;           // yyyyMMdd (일봉) 또는 yyyyMMddHHmm (분봉)
        double[] o, h, l, c, v, a;   // a = 거래대금(원)
        final Map<String, double[]> ind = new HashMap<>();
        long at;

        int n() {
            return c.length;
        }

        int idxOnOrBefore(String day) {      // day 이하 마지막 봉
            int r = -1;
            for (int i = 0; i < d.length; i++) if (d[i].substring(0, 8).compareTo(day) <= 0) r = i;
            return r;
        }
    }

    private final Map<String, Bars> dCache = new ConcurrentHashMap<>();
    private final Map<String, Bars> mCache = new ConcurrentHashMap<>();
    private final Map<String, double[]> fund = new ConcurrentHashMap<>();   // code → [시총(억), PER]

    private File barDir() {
        File h = eng.detHistDir();
        File d = h == null ? null : new File(h.getParentFile(), "fbars");
        if (d != null && !d.exists()) d.mkdirs();
        return d;
    }

    static double num(Object o) {
        String s = Json.s(o).trim().replace(",", "");
        boolean neg = false;
        while (s.startsWith("-") || s.startsWith("+")) {
            if (s.charAt(0) == '-') neg = !neg;
            s = s.substring(1);
        }
        if (s.isEmpty()) return 0;
        try {
            double v = Double.parseDouble(s);
            return neg ? -v : v;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static Bars build(String code, List<double[]> rows, List<String> ds) {
        Bars b = new Bars();
        b.code = code;
        int n = rows.size();
        b.d = ds.toArray(new String[0]);
        b.o = new double[n];
        b.h = new double[n];
        b.l = new double[n];
        b.c = new double[n];
        b.v = new double[n];
        b.a = new double[n];
        for (int i = 0; i < n; i++) {
            double[] r = rows.get(i);
            b.o[i] = r[0] > 0 ? r[0] : r[3];
            b.h[i] = Math.max(r[1], Math.max(b.o[i], r[3]));
            b.l[i] = r[2] > 0 ? Math.min(r[2], Math.min(b.o[i], r[3])) : Math.min(b.o[i], r[3]);
            b.c[i] = r[3];
            b.v[i] = r[4];
            b.a[i] = r[5] > 0 ? r[5] : r[3] * r[4];
        }
        b.at = System.currentTimeMillis();
        return b;
    }

    /** 일봉 (오래된 → 최근). needFrom: 이 날짜 이전 250봉까지 필요 */
    Bars daily(String code, String needFrom, boolean fresh) throws Exception {
        String today = Trader.today();
        Bars b = dCache.get(code);
        if (b == null) b = loadDisk(code);
        boolean stale = b == null || b.n() == 0 || fresh || !today.equals(fmtDay(b.at));
        boolean shortH = b != null && b.n() > 0 && needFrom != null && b.d[0].compareTo(minus(needFrom, 370)) > 0 && b.n() < 1200;
        if (!stale && !shortH) return b;
        Engine.Rest rest = acc.restForQuery();
        int pages = shortH || b == null ? 3 : 1;
        Map<String, Object> r;
        String lk;
        if (Mkt.US) {
            r = rest.call("usa06012", "/api/us/chart", Json.map("stex_tp", Mkt.ex(code), "stk_cd", code, "strt_dt", "", "upd_stkpc_tp", "1", "exrt_appl_tp", "0"));
            lk = "result_list";
        } else {
            r = rest.callAll("ka10081", "/api/dostk/chart", Json.map("stk_cd", code, "base_dt", today, "upd_stkpc_tp", "1"), "stk_dt_pole_chart_qry", pages);
            lk = "stk_dt_pole_chart_qry";
        }
        if (!"0".equals(Json.s(r.get("return_code")).trim())) {
            if (b != null) return b;
            throw new Exception(code + " 일봉 실패: " + Json.s(r.get("return_msg")));
        }
        java.util.TreeMap<String, double[]> m = new java.util.TreeMap<>();
        if (b != null) for (int i = 0; i < b.n(); i++) m.put(b.d[i], new double[]{b.o[i], b.h[i], b.l[i], b.c[i], b.v[i], b.a[i]});
        for (Object o : Json.arr(r.get(lk))) {
            Map<String, Object> x = Json.obj(o);
            String dt = Json.s(x.get("dt")).trim();
            if (dt.length() < 8) continue;
            double c = Math.abs(num(x.get("cur_prc")));
            if (c <= 0) continue;
            double amt = Math.abs(num(x.get("trde_prica"))) * (Mkt.US ? 1 : 1_000_000.0);
            if (Mkt.US) amt = 0;
            m.put(dt.substring(0, 8), new double[]{Math.abs(num(x.get("open_pric"))), Math.abs(num(x.get("high_pric"))), Math.abs(num(x.get("low_pric"))), c,
                    Math.abs(num(x.get(x.containsKey("trde_qty") ? "trde_qty" : "acc_trde_qty"))), amt});
        }
        List<double[]> rows = new ArrayList<>(m.values());
        List<String> ds = new ArrayList<>(m.keySet());
        Bars nb = build(code, rows, ds);
        nb.name = eng.nameOf(code);
        dCache.put(code, nb);
        saveDisk(nb);
        return nb;
    }

    static String fmtDay(long ms) {
        SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd", Locale.KOREA);
        f.setTimeZone(Mkt.tz());
        return f.format(new Date(Mkt.US ? ms + 4 * 3600_000L : ms));
    }

    static String minus(String day, int days) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyyMMdd", Locale.KOREA);
            Date d = f.parse(day);
            return f.format(new Date(d.getTime() - days * 86400_000L));
        } catch (Exception e) {
            return day;
        }
    }

    private Bars loadDisk(String code) {
        try {
            File d = barDir();
            if (d == null) return null;
            File f = new File(d, code.replaceAll("[^A-Za-z0-9._-]", "_") + ".json");
            if (!f.exists()) return null;
            Map<String, Object> m = Json.obj(Json.parse(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8)));
            List<double[]> rows = new ArrayList<>();
            List<String> ds = new ArrayList<>();
            for (Object o : Json.arr(m.get("rows"))) {
                List<Object> r = Json.arr(o);
                ds.add(Json.s(r.get(0)));
                rows.add(new double[]{Json.d(r.get(1), 0), Json.d(r.get(2), 0), Json.d(r.get(3), 0), Json.d(r.get(4), 0), Json.d(r.get(5), 0), Json.d(r.get(6), 0)});
            }
            Bars b = build(code, rows, ds);
            b.at = (long) Json.d(m.get("at"), 0);
            b.name = Json.s(m.get("name"));
            dCache.put(code, b);
            return b;
        } catch (Exception e) {
            return null;
        }
    }

    private void saveDisk(Bars b) {
        try {
            File d = barDir();
            if (d == null) return;
            List<Object> rows = new ArrayList<>();
            int st = Math.max(0, b.n() - 1500);
            for (int i = st; i < b.n(); i++) rows.add(Arrays.asList((Object) b.d[i], b.o[i], b.h[i], b.l[i], b.c[i], b.v[i], b.a[i]));
            try (FileOutputStream o = new FileOutputStream(new File(d, b.code.replaceAll("[^A-Za-z0-9._-]", "_") + ".json"))) {
                o.write(Json.stringify(Json.map("at", (double) b.at, "name", b.name, "rows", rows)).getBytes(StandardCharsets.UTF_8));
            }
        } catch (Exception ignored) {
        }
    }

    /** 분봉 (오래된 → 최근). 키움이 주는 최근 며칠치만 */
    Bars minute(String code, int tic, boolean fresh) throws Exception {
        String key = code + "|" + tic;
        Bars b = mCache.get(key);
        if (b != null && !fresh && System.currentTimeMillis() - b.at < 60_000) return b;
        Engine.Rest rest = acc.restForQuery();
        Map<String, Object> r = Mkt.US ? Candles.usMin(rest, code, tic)
                : rest.callAll("ka10080", "/api/dostk/chart", Json.map("stk_cd", code, "tic_scope", String.valueOf(tic), "upd_stkpc_tp", "1"), "stk_min_pole_chart_qry", 3);
        if (!"0".equals(Json.s(r.get("return_code")).trim())) throw new Exception(code + " 분봉 실패: " + Json.s(r.get("return_msg")));
        java.util.TreeMap<String, double[]> m = new java.util.TreeMap<>();
        for (Object o : Json.arr(r.get(Mkt.US ? "result_list" : "stk_min_pole_chart_qry"))) {
            Map<String, Object> x = Json.obj(o);
            String t = Json.s(x.get("cntr_tm")).trim();
            if (t.length() < 12) continue;
            double c = Math.abs(num(x.get("cur_prc")));
            if (c <= 0) continue;
            double v = Math.abs(num(x.get("trde_qty")));
            m.put(t.substring(0, 12), new double[]{Math.abs(num(x.get("open_pric"))), Math.abs(num(x.get("high_pric"))), Math.abs(num(x.get("low_pric"))), c, v, c * v});
        }
        Bars nb = build(code, new ArrayList<>(m.values()), new ArrayList<>(m.keySet()));
        nb.name = eng.nameOf(code);
        mCache.put(key, nb);
        return nb;
    }

    private double[] fundOf(String code) {
        double[] f = fund.get(code);
        if (f != null) return f;
        try {
            Map<String, Object> js = acc.restForQuery().call("ka10001", "/api/dostk/stkinfo", Json.map("stk_cd", code));
            f = new double[]{Math.abs(num(js.get("mac"))), num(js.get("per"))};
        } catch (Exception e) {
            f = new double[]{0, 0};
        }
        fund.put(code, f);
        return f;
    }

    // ═════════════════ 지표 ═════════════════
    static double[] sma(double[] x, int n) {
        double[] r = new double[x.length];
        Arrays.fill(r, Double.NaN);
        if (n <= 0) return r;
        double s = 0;
        for (int i = 0; i < x.length; i++) {
            s += x[i];
            if (i >= n) s -= x[i - n];
            if (i >= n - 1) r[i] = s / n;
        }
        return r;
    }

    static double[] ema(double[] x, int n) {
        double[] r = new double[x.length];
        Arrays.fill(r, Double.NaN);
        if (n <= 0 || x.length == 0) return r;
        double k = 2.0 / (n + 1), e = Double.NaN, s = 0;
        int cnt = 0;
        for (int i = 0; i < x.length; i++) {
            if (Double.isNaN(x[i])) continue;
            if (Double.isNaN(e)) {
                s += x[i];
                cnt++;
                if (cnt == n) {
                    e = s / n;
                    r[i] = e;
                }
                continue;
            }
            e = x[i] * k + e * (1 - k);
            r[i] = e;
        }
        return r;
    }

    double[] ind(Bars b, String key) {
        double[] r = b.ind.get(key);
        if (r != null) return r;
        String[] p = key.split(":");
        int n = p.length > 1 ? Integer.parseInt(p[1]) : 0;
        switch (p[0]) {
            case "ma":
                r = sma(b.c, n);
                break;
            case "vma":       // 직전 n봉 평균 거래량 (이번 봉 제외)
                double[] s = sma(b.v, n);
                r = new double[b.n()];
                Arrays.fill(r, Double.NaN);
                for (int i = 1; i < b.n(); i++) r[i] = s[i - 1];
                break;
            case "rsi": {
                r = new double[b.n()];
                Arrays.fill(r, Double.NaN);
                double ag = 0, al = 0;
                for (int i = 1; i < b.n(); i++) {
                    double ch = b.c[i] - b.c[i - 1], g = Math.max(ch, 0), lo = Math.max(-ch, 0);
                    if (i <= n) {
                        ag += g / n;
                        al += lo / n;
                        if (i == n) r[i] = al == 0 ? 100 : 100 - 100 / (1 + ag / al);
                    } else {
                        ag = (ag * (n - 1) + g) / n;
                        al = (al * (n - 1) + lo) / n;
                        r[i] = al == 0 ? 100 : 100 - 100 / (1 + ag / al);
                    }
                }
                break;
            }
            case "macd": {          // macd:f:s
                int s2 = Integer.parseInt(p[2]);
                double[] a = ema(b.c, n), c2 = ema(b.c, s2);
                r = new double[b.n()];
                for (int i = 0; i < r.length; i++) r[i] = a[i] - c2[i];
                break;
            }
            case "macds": {         // macds:f:s:g
                double[] m = ind(b, "macd:" + p[1] + ":" + p[2]);
                r = ema(m, Integer.parseInt(p[3]));
                break;
            }
            case "stk": {           // stk:n:k  (slow %K)
                double[] raw = new double[b.n()];
                Arrays.fill(raw, Double.NaN);
                for (int i = n - 1; i < b.n(); i++) {
                    double hh = -1e18, ll = 1e18;
                    for (int j = i - n + 1; j <= i; j++) {
                        hh = Math.max(hh, b.h[j]);
                        ll = Math.min(ll, b.l[j]);
                    }
                    raw[i] = hh > ll ? (b.c[i] - ll) / (hh - ll) * 100 : 50;
                }
                r = smaNan(raw, Integer.parseInt(p[2]));
                break;
            }
            case "std": {
                r = new double[b.n()];
                Arrays.fill(r, Double.NaN);
                double[] m = ind(b, "ma:" + n);
                for (int i = n - 1; i < b.n(); i++) {
                    double ss = 0;
                    for (int j = i - n + 1; j <= i; j++) ss += (b.c[j] - m[i]) * (b.c[j] - m[i]);
                    r[i] = Math.sqrt(ss / n);
                }
                break;
            }
            default:
                r = new double[b.n()];
        }
        b.ind.put(key, r);
        return r;
    }

    static double[] smaNan(double[] x, int n) {
        double[] r = new double[x.length];
        Arrays.fill(r, Double.NaN);
        for (int i = 0; i < x.length; i++) {
            if (i < n - 1) continue;
            double s = 0;
            boolean ok = true;
            for (int j = i - n + 1; j <= i; j++) {
                if (Double.isNaN(x[j])) {
                    ok = false;
                    break;
                }
                s += x[j];
            }
            if (ok) r[i] = s / n;
        }
        return r;
    }

    // ═════════════════ 항목 평가 ═════════════════
    static double pn(Map<String, Object> p, String k, double def) {
        Object o = p.get(k);
        if (o == null || Json.s(o).trim().isEmpty()) return def;
        return Json.d(o, def);
    }

    static boolean has(Map<String, Object> p, String k) {
        Object o = p.get(k);
        return o != null && !Json.s(o).trim().isEmpty();
    }

    static String ps(Map<String, Object> p, String k, String def) {
        String s = Json.s(p.get(k)).trim();
        return s.isEmpty() ? def : s;
    }

    static boolean inRange(Map<String, Object> p, double v) {
        if (has(p, "min") && v < pn(p, "min", 0)) return false;
        if (has(p, "max") && v > pn(p, "max", 0)) return false;
        return true;
    }

    static boolean ok(double x) {
        return !Double.isNaN(x) && !Double.isInfinite(x);
    }

    /** 항목 하나를 봉 i 에서 평가 */
    boolean item(Map<String, Object> it, Bars b, int i0) {
        Map<String, Object> p = Json.obj(it.get("p"));
        int i = i0 - (int) pn(it, "ago", 0);
        if (i < 0 || i >= b.n()) return false;
        String t = Json.s(it.get("t"));
        double c = b.c[i];
        switch (t) {
            case "price":
                return inRange(p, c);
            case "chg": {
                int n = Math.max(1, (int) pn(p, "n", 1));
                if (i - n < 0 || b.c[i - n] <= 0) return false;
                return inRange(p, (c / b.c[i - n] - 1) * 100);
            }
            case "hi":
            case "lo": {
                int n = Math.max(2, (int) pn(p, "n", 60));
                if (i - n + 1 < 0) return false;
                boolean hi = t.equals("hi");
                String by = ps(p, "by", "close");
                double cur = by.equals("close") ? c : (hi ? b.h[i] : b.l[i]);
                for (int j = i - n + 1; j < i; j++) {
                    double x = by.equals("close") ? b.c[j] : (hi ? b.h[j] : b.l[j]);
                    if (hi ? x >= cur : x <= cur) return false;
                }
                return true;
            }
            case "vol":
                return inRange(p, b.v[i]);
            case "amt":
                return inRange(p, b.a[i] / 1e8 * (Mkt.US ? 1e8 / 1e6 : 1));     // 국내 억원 / 미국 백만달러
            case "volr": {
                double[] vm = ind(b, "vma:" + Math.max(1, (int) pn(p, "n", 20)));
                return ok(vm[i]) && vm[i] > 0 && b.v[i] >= pn(p, "k", 2) * vm[i];
            }
            case "ma_arr": {
                List<Integer> ps = new ArrayList<>();
                for (String k : new String[]{"p1", "p2", "p3", "p4"}) {
                    int n = (int) pn(p, k, 0);
                    if (n > 0) ps.add(n);
                }
                if (ps.size() < 2) return false;
                Collections.sort(ps);
                boolean up = !"down".equals(ps(p, "dir", "up"));
                double prev = Double.NaN;
                for (int n : ps) {
                    double m = ind(b, "ma:" + n)[i];
                    if (!ok(m)) return false;
                    if (ok(prev) && (up ? !(prev > m) : !(prev < m))) return false;
                    prev = m;
                }
                return true;
            }
            case "ma_x": {
                double[] a = ind(b, "ma:" + (int) pn(p, "a", 5)), bb = ind(b, "ma:" + (int) pn(p, "b", 20));
                boolean up = !"down".equals(ps(p, "dir", "up"));
                int w = Math.max(1, (int) pn(p, "w", 1));
                for (int j = i; j > i - w && j >= 1; j--) {
                    if (!ok(a[j]) || !ok(bb[j]) || !ok(a[j - 1]) || !ok(bb[j - 1])) continue;
                    if (up ? (a[j - 1] <= bb[j - 1] && a[j] > bb[j]) : (a[j - 1] >= bb[j - 1] && a[j] < bb[j])) return true;
                }
                return false;
            }
            case "ma_pos": {
                double[] m = ind(b, "ma:" + (int) pn(p, "n", 20));
                if (!ok(m[i])) return false;
                switch (ps(p, "pos", "above")) {
                    case "below": return c < m[i];
                    case "cross_up": return i >= 1 && ok(m[i - 1]) && b.c[i - 1] <= m[i - 1] && c > m[i];
                    case "cross_dn": return i >= 1 && ok(m[i - 1]) && b.c[i - 1] >= m[i - 1] && c < m[i];
                    default: return c > m[i];
                }
            }
            case "ma_gap": {
                double m = ind(b, "ma:" + (int) pn(p, "n", 20))[i];
                return ok(m) && m > 0 && inRange(p, c / m * 100);
            }
            case "candle": {
                double o = b.o[i];
                if (o <= 0) return false;
                double body = Math.abs(c - o) / o * 100;
                String k = ps(p, "kind", "bull");
                if (k.equals("bull") && !(c > o)) return false;
                if (k.equals("bear") && !(c < o)) return false;
                if (k.equals("doji") && !(body <= Math.max(0.3, pn(p, "max", 0.3)))) return false;
                return k.equals("doji") || inRange(p, body);
            }
            case "seq": {
                int n = Math.max(1, (int) pn(p, "n", 3));
                String k = ps(p, "kind", "bull");
                for (int j = i; j > i - n; j--) {
                    if (j < 0) return false;
                    boolean okb;
                    switch (k) {
                        case "bear": okb = b.c[j] < b.o[j]; break;
                        case "up": okb = j >= 1 && b.c[j] > b.c[j - 1]; break;
                        case "down": okb = j >= 1 && b.c[j] < b.c[j - 1]; break;
                        default: okb = b.c[j] > b.o[j];
                    }
                    if (!okb) return false;
                }
                return true;
            }
            case "gap": {
                if (i < 1) return false;
                boolean up = !"down".equals(ps(p, "dir", "up"));
                double g = up ? (b.o[i] / b.h[i - 1] - 1) * 100 : (1 - b.o[i] / b.l[i - 1]) * 100;
                return g > 0 && g >= pn(p, "min", 0);
            }
            case "rsi": {
                double[] r = ind(b, "rsi:" + Math.max(2, (int) pn(p, "n", 14)));
                if (!ok(r[i])) return false;
                String m = ps(p, "mode", "range");
                double lv = pn(p, "lvl", 30);
                if (m.equals("up")) return i >= 1 && ok(r[i - 1]) && r[i - 1] <= lv && r[i] > lv;
                if (m.equals("down")) return i >= 1 && ok(r[i - 1]) && r[i - 1] >= lv && r[i] < lv;
                return inRange(p, r[i]);
            }
            case "macd": {
                String k = (int) pn(p, "f", 12) + ":" + (int) pn(p, "s", 26);
                double[] m = ind(b, "macd:" + k), s = ind(b, "macds:" + k + ":" + (int) pn(p, "g", 9));
                String mode = ps(p, "mode", "sig_up");
                if (mode.equals("above0")) return ok(m[i]) && m[i] > 0;
                if (mode.equals("below0")) return ok(m[i]) && m[i] < 0;
                int w = Math.max(1, (int) pn(p, "w", 1));
                for (int j = i; j > i - w && j >= 1; j--) {
                    if (!ok(m[j]) || !ok(m[j - 1])) continue;
                    if (mode.equals("zero_up") && m[j - 1] <= 0 && m[j] > 0) return true;
                    if (!ok(s[j]) || !ok(s[j - 1])) continue;
                    if (mode.equals("sig_up") && m[j - 1] <= s[j - 1] && m[j] > s[j]) return true;
                    if (mode.equals("sig_dn") && m[j - 1] >= s[j - 1] && m[j] < s[j]) return true;
                }
                return false;
            }
            case "stoch": {
                String k = (int) pn(p, "n", 12) + ":" + (int) pn(p, "k", 5);
                double[] K = ind(b, "stk:" + k);
                double[] D = b.ind.computeIfAbsent("stkd:" + k + ":" + (int) pn(p, "d", 3), x -> smaNan(K, (int) pn(p, "d", 3)));
                if (!ok(K[i])) return false;
                String mode = ps(p, "mode", "range");
                if (mode.equals("gc")) return i >= 1 && ok(D[i]) && ok(D[i - 1]) && ok(K[i - 1]) && K[i - 1] <= D[i - 1] && K[i] > D[i];
                if (mode.equals("dc")) return i >= 1 && ok(D[i]) && ok(D[i - 1]) && ok(K[i - 1]) && K[i - 1] >= D[i - 1] && K[i] < D[i];
                return inRange(p, K[i]);
            }
            case "bb": {
                int n = Math.max(2, (int) pn(p, "n", 20));
                double m = ind(b, "ma:" + n)[i], sd = ind(b, "std:" + n)[i], kk = pn(p, "k", 2);
                if (!ok(m) || !ok(sd) || m <= 0) return false;
                double up = m + kk * sd, lo = m - kk * sd;
                switch (ps(p, "mode", "up_break")) {
                    case "lo_break": return c < lo;
                    case "above_mid": return c > m;
                    case "width_le": return (up - lo) / m * 100 <= pn(p, "width", 10);
                    default: return c > up;
                }
            }
            case "mcap":
                return inRange(p, fundOf(b.code)[0]);
            case "per": {
                double per = fundOf(b.code)[1];
                return per != 0 && inRange(p, per);
            }
            default:
                return false;
        }
    }

    // ═════════════════ 조합식 ═════════════════
    /** "A and (B or not C)" → 평가 트리. 그리고/또는/아님, & | ! 도 됨 */
    static final class Expr {
        final List<String> tk = new ArrayList<>();
        int pos = 0;
        final Set<String> ids;

        Expr(String s, Set<String> ids) throws Exception {
            this.ids = ids;
            String x = s == null ? "" : s.replace("그리고", " and ").replace("또는", " or ").replace("아님", " not ")
                    .replace("&&", " and ").replace("||", " or ").replace("&", " and ").replace("|", " or ").replace("!", " not ")
                    .replace("(", " ( ").replace(")", " ) ");
            for (String t : x.trim().split("\\s+"))
                if (!t.isEmpty()) tk.add(t.matches("(?i)and|or|not") ? t.toLowerCase(Locale.ROOT) : t.toUpperCase(Locale.ROOT));
            if (tk.isEmpty()) throw new Exception("조합식이 비어 있습니다");
            Object tree = or();
            if (pos != tk.size()) throw new Exception("조합식 오류: '" + tk.get(pos) + "' 근처");
            this.tree = tree;
        }

        Object tree;

        private String peek() {
            return pos < tk.size() ? tk.get(pos) : "";
        }

        private Object or() throws Exception {
            Object l = and();
            while (peek().equals("or")) {
                pos++;
                l = Arrays.asList("or", l, and());
            }
            return l;
        }

        private Object and() throws Exception {
            Object l = not();
            while (peek().equals("and")) {
                pos++;
                l = Arrays.asList("and", l, not());
            }
            return l;
        }

        private Object not() throws Exception {
            if (peek().equals("not")) {
                pos++;
                return Arrays.asList("not", not());
            }
            return atom();
        }

        private Object atom() throws Exception {
            String t = peek();
            if (t.equals("(")) {
                pos++;
                Object e = or();
                if (!peek().equals(")")) throw new Exception("조합식 괄호가 안 맞습니다");
                pos++;
                return e;
            }
            if (t.isEmpty()) throw new Exception("조합식이 덜 끝났습니다");
            if (!ids.contains(t)) throw new Exception("조합식의 '" + t + "' 항목이 없습니다");
            pos++;
            return t;
        }

        @SuppressWarnings("unchecked")
        static boolean eval(Object n, Map<String, Boolean> v) {
            if (n instanceof String) return Boolean.TRUE.equals(v.get(n));
            List<Object> l = (List<Object>) n;
            switch ((String) l.get(0)) {
                case "not": return !eval(l.get(1), v);
                case "and": return eval(l.get(1), v) && eval(l.get(2), v);
                default: return eval(l.get(1), v) || eval(l.get(2), v);
            }
        }
    }

    static final class Compiled {
        Map<String, Object> f;
        List<Map<String, Object>> items = new ArrayList<>();
        Object tree;
        boolean minute;
        int tic;
        String name;
    }

    Compiled compile(Map<String, Object> f) throws Exception {
        Compiled c = new Compiled();
        c.f = f;
        c.name = Json.s(f.get("name")).trim();
        c.minute = "m".equals(Json.s(f.get("tf")));
        c.tic = Math.max(1, (int) Json.d(f.get("tic"), 5));
        Set<String> ids = new LinkedHashSet<>();
        for (Object o : Json.arr(f.get("items"))) {
            Map<String, Object> it = Json.obj(o);
            String id = Json.s(it.get("id")).trim().toUpperCase(Locale.ROOT);
            if (id.isEmpty()) continue;
            if (cat(Json.s(it.get("t"))) == null) throw new Exception("항목 " + id + ": 알 수 없는 종류");
            if (!ids.add(id)) throw new Exception("항목 " + id + " 가 두 번 있습니다");
            it.put("id", id);
            c.items.add(it);
        }
        if (c.items.isEmpty()) throw new Exception("항목을 하나 이상 넣으세요");
        String ex = Json.s(f.get("expr")).trim();
        if (ex.isEmpty()) ex = String.join(" and ", ids);
        c.tree = new Expr(ex, ids).tree;
        return c;
    }

    boolean eval(Compiled c, Bars b, int i) {
        Map<String, Boolean> v = new HashMap<>();
        for (Map<String, Object> it : c.items) v.put(Json.s(it.get("id")), item(it, b, i));
        return Expr.eval(c.tree, v);
    }

    // ═════════════════ 사람이 읽는 설명 / 영웅문 안내 ═════════════════
    static String v(Map<String, Object> p, String k) {
        double d = pn(p, k, 0);
        return d == Math.rint(d) ? String.format(Locale.KOREA, "%,d", (long) d) : String.format(Locale.KOREA, "%,.2f", d);
    }

    static String range(Map<String, Object> p, String unit) {
        boolean a = has(p, "min"), b = has(p, "max");
        if (a && b) return v(p, "min") + unit + " ~ " + v(p, "max") + unit;
        if (a) return v(p, "min") + unit + " 이상";
        if (b) return v(p, "max") + unit + " 이하";
        return "제한 없음";
    }

    static String opt(Map<String, Object> catItem, String k, String val) {
        for (Object o : Json.arr(catItem.get("params"))) {
            Map<String, Object> pp = Json.obj(o);
            if (!k.equals(pp.get("k"))) continue;
            for (Object x : Json.arr(pp.get("opts"))) {
                List<Object> l = Json.arr(x);
                if (val.equals(Json.s(l.get(0)))) return Json.s(l.get(1));
            }
        }
        return val;
    }

    public static String label(Map<String, Object> it) {
        String t = Json.s(it.get("t"));
        Map<String, Object> ci = cat(t);
        if (ci == null) return t;
        Map<String, Object> p = Json.obj(it.get("p"));
        String u = Mkt.US ? "$" : "원", s;
        switch (t) {
            case "price": s = "주가 " + range(p, u); break;
            case "chg": s = (int) pn(p, "n", 1) + "봉 전 대비 등락률 " + range(p, "%"); break;
            case "hi": s = (int) pn(p, "n", 60) + "봉 " + ("high".equals(ps(p, "by", "close")) ? "고가" : "종가") + " 신고가"; break;
            case "lo": s = (int) pn(p, "n", 60) + "봉 " + ("low".equals(ps(p, "by", "close")) ? "저가" : "종가") + " 신저가"; break;
            case "vol": s = "거래량 " + range(p, "주"); break;
            case "amt": s = "거래대금 " + range(p, Mkt.US ? "백만$" : "억"); break;
            case "volr": s = "거래량이 직전 " + (int) pn(p, "n", 20) + "봉 평균의 " + v(p, "k") + "배 이상"; break;
            case "ma_arr": {
                List<String> l = new ArrayList<>();
                for (String k : new String[]{"p1", "p2", "p3", "p4"}) if (pn(p, k, 0) > 0) l.add(String.valueOf((int) pn(p, k, 0)));
                boolean up = !"down".equals(ps(p, "dir", "up"));
                if (!up) Collections.reverse(l);
                s = "이평 " + (up ? "정배열 " : "역배열 ") + String.join(up ? ">" : "<", l);
                break;
            }
            case "ma_x": s = (int) pn(p, "a", 5) + "이평이 " + (int) pn(p, "b", 20) + "이평 " + ("down".equals(ps(p, "dir", "up")) ? "하향 돌파(데드)" : "상향 돌파(골든)")
                    + ((int) pn(p, "w", 1) > 1 ? " · 최근 " + (int) pn(p, "w", 1) + "봉 안" : ""); break;
            case "ma_pos": s = "종가가 " + (int) pn(p, "n", 20) + "이평 " + opt(ci, "pos", ps(p, "pos", "above")).replace("이평 ", ""); break;
            case "ma_gap": s = (int) pn(p, "n", 20) + "이평 이격도 " + range(p, ""); break;
            case "candle": {
                String k = ps(p, "kind", "bull");
                s = opt(ci, "kind", k) + (k.equals("doji") ? "" : (has(p, "min") || has(p, "max") ? " · 몸통 " + range(p, "%") : ""));
                break;
            }
            case "seq": s = (int) pn(p, "n", 3) + "봉 " + opt(ci, "kind", ps(p, "kind", "bull")); break;
            case "gap": s = ("down".equals(ps(p, "dir", "up")) ? "갭하락 " : "갭상승 ") + v(p, "min") + "% 이상"; break;
            case "rsi": {
                String m = ps(p, "mode", "range");
                s = "RSI(" + (int) pn(p, "n", 14) + ") " + (m.equals("range") ? range(p, "") : v(p, "lvl") + (m.equals("up") ? " 상향 돌파" : " 하향 이탈"));
                break;
            }
            case "macd": s = "MACD(" + (int) pn(p, "f", 12) + "," + (int) pn(p, "s", 26) + "," + (int) pn(p, "g", 9) + ") " + opt(ci, "mode", ps(p, "mode", "sig_up"))
                    + ((int) pn(p, "w", 1) > 1 && ps(p, "mode", "sig_up").matches("sig_up|sig_dn|zero_up") ? " · 최근 " + (int) pn(p, "w", 1) + "봉 안" : ""); break;
            case "stoch": {
                String m = ps(p, "mode", "range");
                s = "스토캐스틱(" + (int) pn(p, "n", 12) + "," + (int) pn(p, "k", 5) + "," + (int) pn(p, "d", 3) + ") " + (m.equals("range") ? "%K " + range(p, "") : opt(ci, "mode", m));
                break;
            }
            case "bb": {
                String m = ps(p, "mode", "up_break");
                s = "볼린저(" + (int) pn(p, "n", 20) + "," + (has(p, "k") ? v(p, "k") : "2") + ") " + (m.equals("width_le") ? "밴드폭 " + v(p, "width") + "% 이하" : opt(ci, "mode", m));
                break;
            }
            case "mcap": s = "시가총액 " + range(p, "억"); break;
            case "per": s = "PER " + range(p, ""); break;
            default: s = t;
        }
        int ago = (int) pn(it, "ago", 0);
        return (ago > 0 ? "[" + ago + "봉 전] " : "") + s;
    }

    /** 영웅문 [0150] 에서 따라 만드는 안내문 */
    public static String heroGuide(Map<String, Object> f) {
        StringBuilder sb = new StringBuilder();
        boolean m = "m".equals(Json.s(f.get("tf")));
        sb.append("■ 조건식: ").append(Json.s(f.get("name"))).append("\n");
        sb.append("■ 봉 단위: ").append(m ? (int) Json.d(f.get("tic"), 5) + "분봉" : "일봉").append("\n");
        sb.append("■ 만드는 곳: 영웅문").append(Mkt.US ? "Global → 해외 조건검색" : "4 → [0150] 조건검색 → ‘새 조건식’").append("\n\n");
        sb.append("1) 아래 항목을 차례로 추가합니다. 화면 왼쪽 항목 검색창에 ‘검색어’를 입력하면 바로 찾을 수 있습니다.\n");
        sb.append("   각 항목 설정 창에서 ‘").append(m ? "분봉 " + (int) Json.d(f.get("tic"), 5) + "분" : "일봉").append("’ 과 기준봉(0봉전)을 맞춰 주세요.\n\n");
        for (Object o : Json.arr(f.get("items"))) {
            Map<String, Object> it = Json.obj(o);
            Map<String, Object> ci = cat(Json.s(it.get("t")));
            if (ci == null) continue;
            sb.append("  ").append(Json.s(it.get("id"))).append(". ").append(Json.s(ci.get("name"))).append("  (검색어: ").append(Json.s(ci.get("hero"))).append(")\n");
            sb.append("     값: ").append(label(it)).append("\n");
            int ago = (int) pn(it, "ago", 0);
            if (ago > 0) sb.append("     기준봉: ").append(ago).append("봉 전\n");
        }
        String ex = Json.s(f.get("expr")).trim();
        if (ex.isEmpty()) {
            List<String> ids = new ArrayList<>();
            for (Object o : Json.arr(f.get("items"))) ids.add(Json.s(Json.obj(o).get("id")));
            ex = String.join(" and ", ids);
        }
        sb.append("\n2) 아래쪽 ‘조합식’ 칸에 그대로 입력: ").append(ex).append("\n");
        sb.append("   (and = 그리고, or = 또는, ! = 아님 · 영웅문은 not 대신 ! 를 씁니다)\n");
        sb.append("\n3) ‘검색’으로 확인한 뒤 ‘내 조건식 저장’ → 이름: ").append(Json.s(f.get("name"))).append("\n");
        sb.append("4) StockAlert 🔎조건식 탭 → ↻ 목록 불러오기 → 슬롯에서 선택하면 키움 실시간 조건검색으로 씁니다.\n");
        sb.append("\n※ 영웅문 항목 이름·계산 방식은 앱과 조금 다를 수 있어 검색 결과 종목 수가 다를 수 있습니다.\n");
        return sb.toString();
    }

    // ═════════════════ 종목 범위 ═════════════════
    static final String[] SKIP = {"KODEX", "TIGER", "KBSTAR", "RISE", "ACE ", "SOL ", "HANARO", "KOSEF", "ARIRANG", "PLUS ", "KIWOOM", "1Q ", "TIMEFOLIO",
            "WON ", "BNK ", "마이티", "히어로즈", "TRUE ", "ETN", "스팩", "선물", "레버리지", "인버스", "TREX", "FOCUS", "파워 ", "VITA", "KoAct"};

    static boolean etfLike(String name) {
        String n = name.toUpperCase(Locale.ROOT) + " ";
        for (String s : SKIP) if (n.contains(s.toUpperCase(Locale.ROOT))) return true;
        return false;
    }

    /** [코드, 이름] 목록 */
    List<String[]> universe(Map<String, Object> u, List<String> notes) throws Exception {
        String kind = Json.s(u.get("kind"));
        if (kind.isEmpty()) kind = "top";
        int n = Math.max(10, Math.min(1000, (int) Json.d(u.get("n"), 300)));
        boolean skip = !u.containsKey("skip_etf") || Json.b(u.get("skip_etf"));
        LinkedHashMap<String, String> out = new LinkedHashMap<>();
        Engine.Rest rest = acc.restForQuery();
        if (Mkt.US && (kind.equals("top") || kind.equals("k200"))) {
            notes.add("미국 앱은 거래대금 상위·지수 구성 목록이 없어 관심·검출 종목으로 검사합니다");
            kind = "watch";
        }
        switch (kind) {
            case "top": {
                Map<String, Object> r = rest.callAll("ka10032", "/api/dostk/rkinfo", Json.map("mrkt_tp", "000", "mang_stk_incls", "0", "stex_tp", "1"),
                        "trde_prica_upper", Math.max(1, n / 50 + 2));
                for (Object o : Json.arr(r.get("trde_prica_upper"))) {
                    Map<String, Object> x = Json.obj(o);
                    String c = Engine.cleanCode(x.get("stk_cd")), nm = Json.s(x.get("stk_nm")).trim();
                    if (c.isEmpty() || (skip && etfLike(nm))) continue;
                    out.put(c, nm);
                    if (out.size() >= n) break;
                }
                notes.add("거래대금 상위 " + out.size() + "종목 (오늘 기준 순위" + (skip ? " · ETF·ETN·스팩 제외" : "") + ")");
                break;
            }
            case "k200": {
                Map<String, Object> r = rest.callAll("ka20002", "/api/dostk/sect", Json.map("mrkt_tp", "2", "inds_cd", "201", "stex_tp", "1"), "inds_stkpc", 5);
                for (Object o : Json.arr(r.get("inds_stkpc"))) {
                    Map<String, Object> x = Json.obj(o);
                    String c = Engine.cleanCode(x.get("stk_cd"));
                    if (!c.isEmpty()) out.put(c, Json.s(x.get("stk_nm")).trim());
                }
                int k2 = out.size();
                Map<String, Object> q = rest.callAll("ka20002", "/api/dostk/sect", Json.map("mrkt_tp", "1", "inds_cd", "150", "stex_tp", "1"), "inds_stkpc", 5);
                int kq = 0;
                for (Object o : Json.arr(q.get("inds_stkpc"))) {
                    Map<String, Object> x = Json.obj(o);
                    String c = Engine.cleanCode(x.get("stk_cd"));
                    if (!c.isEmpty() && out.put(c, Json.s(x.get("stk_nm")).trim()) == null) kq++;
                }
                if (kq < 50) {        // 코스닥150 목록을 못 받으면 코스닥 거래대금 상위 150 으로 대신
                    Map<String, Object> t = rest.callAll("ka10032", "/api/dostk/rkinfo", Json.map("mrkt_tp", "101", "mang_stk_incls", "0", "stex_tp", "1"), "trde_prica_upper", 5);
                    for (Object o : Json.arr(t.get("trde_prica_upper"))) {
                        Map<String, Object> x = Json.obj(o);
                        String c = Engine.cleanCode(x.get("stk_cd")), nm = Json.s(x.get("stk_nm")).trim();
                        if (c.isEmpty() || etfLike(nm) || out.containsKey(c)) continue;
                        out.put(c, nm);
                        if (++kq >= 150) break;
                    }
                    notes.add("코스피200 " + k2 + "종목 + 코스닥 거래대금 상위 " + kq + "종목 (코스닥150 목록 대신)");
                } else notes.add("코스피200 " + k2 + "종목 + 코스닥150 " + kq + "종목");
                break;
            }
            case "custom": {
                for (String c : Json.s(u.get("codes")).split("[,\\s]+")) {
                    String cc = Engine.cleanCode(c);
                    if (!cc.isEmpty()) out.put(cc, eng.nameOf(cc));
                }
                notes.add("직접 고른 " + out.size() + "종목");
                break;
            }
            default: {
                for (String c : eng.manualCodes()) out.put(c, eng.nameOf(c));
                for (String c : eng.detectedCodes()) out.put(c, eng.nameOf(c));
                for (Map<String, Object> p : tr.positionsBrief()) out.put(Json.s(p.get("code")), Json.s(p.get("name")));
                notes.add("관심·검출·보유 " + out.size() + "종목");
            }
        }
        List<String[]> l = new ArrayList<>();
        for (Map.Entry<String, String> e : out.entrySet()) l.add(new String[]{e.getKey(), e.getValue()});
        return l;
    }

    // ═════════════════ 오래 걸리는 작업 (검증 · 추출 · 지금 검색) ═════════════════
    static final class Job {
        String kind, title;
        volatile int done, total;
        volatile String msg = "";
        volatile boolean finished, cancel, ok;
        Map<String, Object> result;
        long started = System.currentTimeMillis();
    }

    private volatile Job job;

    public Map<String, Object> jobView() {
        Job j = job;
        if (j == null) return Json.map("running", false);
        return Json.map("running", !j.finished, "kind", j.kind, "title", j.title, "done", (double) j.done, "total", (double) j.total,
                "msg", j.msg, "ok", j.ok, "finished", j.finished, "sec", (double) ((System.currentTimeMillis() - j.started) / 1000),
                "result", j.finished ? j.result : null);
    }

    public Object[] cancel() {
        Job j = job;
        if (j != null) j.cancel = true;
        return new Object[]{true, "취소 요청"};
    }

    interface Work {
        Map<String, Object> run(Job j) throws Exception;
    }

    private Object[] start(String kind, String title, Work w) {
        Job cur = job;
        if (cur != null && !cur.finished) return new Object[]{false, "이미 작업 중입니다: " + cur.title};
        Job j = new Job();
        j.kind = kind;
        j.title = title;
        job = j;
        Thread t = new Thread(() -> {
            try {
                j.result = w.run(j);
                j.ok = true;
                if (j.msg.isEmpty() || j.msg.startsWith("받는 중")) j.msg = "완료";
            } catch (Exception e) {
                j.ok = false;
                j.msg = j.cancel ? "취소됨" : "오류: " + e.getMessage();
                Logx.add("🛠 " + title + " 실패: " + e.getMessage(), "warn");
            }
            j.finished = true;
        }, "formula-job");
        t.setDaemon(true);
        t.start();
        return new Object[]{true, title + " 시작"};
    }

    private List<Bars> loadAll(Job j, List<String[]> codes, boolean minute, int tic, String needFrom, boolean fresh) throws Exception {
        List<Bars> out = new ArrayList<>();
        j.total = codes.size();
        j.done = 0;
        int fail = 0;
        for (String[] c : codes) {
            if (j.cancel) throw new Exception("취소됨");
            j.msg = "받는 중 " + (j.done + 1) + "/" + codes.size() + " · " + c[1];
            try {
                Bars b = minute ? minute(c[0], tic, fresh) : daily(c[0], needFrom, fresh);
                if (!c[1].isEmpty()) b.name = c[1];
                if (b.name.isEmpty()) b.name = c[0];
                if (b.n() > 0) out.add(b);
            } catch (Exception e) {
                if (++fail <= 3) Logx.add("🛠 " + c[0] + " 시세 실패: " + e.getMessage(), "debug");
            }
            j.done++;
        }
        if (out.isEmpty()) throw new Exception("시세를 받지 못했습니다 (키움 연결·키 확인)");
        return out;
    }

    /** 지금 조건을 만족하는 종목 (마지막 봉 기준) */
    public Object[] scanNow(Map<String, Object> f, Map<String, Object> u) {
        final Compiled c;
        try {
            c = compile(f);
        } catch (Exception e) {
            return new Object[]{false, e.getMessage()};
        }
        return start("scan", "지금 검색: " + c.name, j -> {
            List<String> notes = new ArrayList<>();
            List<String[]> codes = universe(u, notes);
            List<Bars> bars = loadAll(j, codes, c.minute, c.tic, null, true);
            List<Object> hits = new ArrayList<>();
            for (Bars b : bars) {
                int i = b.n() - 1;
                if (i < 1 || !eval(c, b, i)) continue;
                hits.add(Json.map("code", b.code, "name", b.name, "price", b.c[i], "rate", b.c[i - 1] > 0 ? (b.c[i] / b.c[i - 1] - 1) * 100 : 0,
                        "amt", b.a[i], "date", b.d[i]));
            }
            Collections.sort(hits, (x, y) -> Double.compare(Json.d(Json.obj(y).get("amt"), 0), Json.d(Json.obj(x).get("amt"), 0)));
            j.msg = hits.size() + "종목 검색됨";
            return Json.map("hits", hits, "checked", (double) bars.size(), "notes", notes);
        });
    }

    // ───────── 검증 (백테스트) ─────────
    public Object[] backtest(Map<String, Object> f, Map<String, Object> o) {
        final Compiled c;
        try {
            c = compile(f);
        } catch (Exception e) {
            return new Object[]{false, e.getMessage()};
        }
        String from = Json.s(o.get("from")).replace("-", ""), to = Json.s(o.get("to")).replace("-", "");
        if (!from.matches("\\d{8}") || !to.matches("\\d{8}") || from.compareTo(to) > 0) return new Object[]{false, "기간을 확인하세요"};
        List<Integer> holds = new ArrayList<>();
        for (Object h : Json.arr(o.get("holds"))) if (Json.d(h, 0) > 0) holds.add((int) Json.d(h, 0));
        if (holds.isEmpty()) holds = c.minute ? Arrays.asList(5, 10, 30, 60) : Arrays.asList(1, 3, 5, 10);
        final List<Integer> H = holds;
        boolean nextOpen = !"close".equals(Json.s(o.get("entry")));
        boolean firstOnly = !o.containsKey("first_only") || Json.b(o.get("first_only"));
        double cost = Json.d(o.get("cost"), Mkt.US ? 0.1 : 0.25) / 100;
        Map<String, Object> u = Json.obj(o.get("universe"));
        return start("bt", "검증: " + c.name, j -> {
            List<String> notes = new ArrayList<>();
            List<String[]> codes = universe(u, notes);
            List<Bars> bars = loadAll(j, codes, c.minute, c.tic, from, false);
            j.msg = "계산 중…";
            int nh = H.size();
            List<List<Double>> rets = new ArrayList<>(), mx = new ArrayList<>(), mn = new ArrayList<>();
            for (int k = 0; k < nh; k++) {
                rets.add(new ArrayList<>());
                mx.add(new ArrayList<>());
                mn.add(new ArrayList<>());
            }
            List<Double> base = new ArrayList<>();           // 같은 기간 아무 날이나 샀을 때 (비교 기준, 대표 보유기간)
            int main = Math.min(nh - 1, c.minute ? 1 : 2);
            java.util.TreeMap<String, double[]> perDay = new java.util.TreeMap<>();   // 날짜 → [신호수, 대표수익합, 완료수]
            List<Map<String, Object>> sig = new ArrayList<>();
            int bnCount = 0;
            for (Bars b : bars) {
                if (j.cancel) throw new Exception("취소됨");
                boolean prev = false;
                for (int i = 1; i < b.n(); i++) {
                    String day = b.d[i].substring(0, 8);
                    if (day.compareTo(from) < 0) continue;
                    if (day.compareTo(to) > 0) break;
                    int ei = nextOpen ? i + 1 : i;
                    // 기준선
                    int hb = H.get(main);
                    int xb = exitIdx(b, ei, hb, c.minute);
                    if (ei < b.n() && xb > 0 && (bnCount++ % 3 == 0)) {
                        double en = nextOpen ? b.o[ei] : b.c[i];
                        if (en > 0) base.add(b.c[xb] / en - 1 - cost);
                    }
                    boolean hit = eval(c, b, i);
                    boolean take = hit && !(firstOnly && prev);
                    prev = hit;
                    if (!take) continue;
                    double en = ei < b.n() ? (nextOpen ? b.o[ei] : b.c[i]) : 0;
                    Map<String, Object> s = new LinkedHashMap<>();
                    s.put("date", b.d[i]);
                    s.put("code", b.code);
                    s.put("name", b.name);
                    s.put("entry", en);
                    List<Object> rr = new ArrayList<>();
                    for (int k = 0; k < nh; k++) {
                        int x = en > 0 ? exitIdx(b, ei, H.get(k), c.minute) : -1;
                        if (x < 0) {
                            rr.add(null);
                            continue;
                        }
                        double r = b.c[x] / en - 1 - cost, hi = -1, lo = 1;
                        for (int q = ei; q <= x; q++) {
                            hi = Math.max(hi, b.h[q] / en - 1);
                            lo = Math.min(lo, b.l[q] / en - 1);
                        }
                        rets.get(k).add(r);
                        mx.get(k).add(hi);
                        mn.get(k).add(lo);
                        rr.add(r * 100);
                        if (k == main) {
                            s.put("max", hi * 100);
                            s.put("min", lo * 100);
                        }
                    }
                    s.put("rets", rr);
                    double[] pd = perDay.computeIfAbsent(day, z -> new double[3]);
                    pd[0]++;
                    if (rr.get(main) != null) {
                        pd[1] += (Double) rr.get(main);
                        pd[2]++;
                    }
                    sig.add(s);
                }
            }
            List<Object> stats = new ArrayList<>();
            for (int k = 0; k < nh; k++) stats.add(stat(H.get(k), rets.get(k), mx.get(k), mn.get(k)));
            List<Object> days = new ArrayList<>();
            for (Map.Entry<String, double[]> e : perDay.entrySet())
                days.add(Arrays.asList((Object) e.getKey(), e.getValue()[0], e.getValue()[2] > 0 ? e.getValue()[1] / e.getValue()[2] : null));
            Collections.sort(sig, (x, y) -> Json.s(y.get("date")).compareTo(Json.s(x.get("date"))));
            Map<String, Object> bs = stat(H.get(main), base, new ArrayList<>(), new ArrayList<>());
            j.msg = "신호 " + sig.size() + "건";
            lastBt = Json.map("f", f, "holds", new ArrayList<Object>(H), "signals", new ArrayList<Object>(sig), "stats", stats, "from", from, "to", to);
            return Json.map("stats", stats, "base", bs, "main", (double) main, "holds", new ArrayList<Object>(H), "days", days,
                    "signals", new ArrayList<Object>(sig.subList(0, Math.min(400, sig.size()))), "total_signals", (double) sig.size(),
                    "checked", (double) bars.size(), "notes", notes, "from", from, "to", to, "minute", c.minute, "next_open", nextOpen,
                    "cost", cost * 100, "first_only", firstOnly);
        });
    }

    private volatile Map<String, Object> lastBt;

    static int exitIdx(Bars b, int ei, int h, boolean minute) {
        if (ei >= b.n()) return -1;
        int x = ei + h - 1;
        if (minute) {          // 분봉: 같은 날 안에서만
            String d0 = b.d[ei].substring(0, 8);
            int last = ei;
            for (int q = ei; q < b.n() && q <= x; q++) {
                if (!b.d[q].substring(0, 8).equals(d0)) break;
                last = q;
            }
            if (x >= b.n() && last == b.n() - 1) return -1;
            return last;
        }
        return x < b.n() ? x : -1;
    }

    static Map<String, Object> stat(int h, List<Double> r, List<Double> mx, List<Double> mn) {
        int n = r.size();
        if (n == 0) return Json.map("hold", (double) h, "n", 0.0);
        List<Double> s = new ArrayList<>(r);
        Collections.sort(s);
        double sum = 0, win = 0, gp = 0, gl = 0;
        for (double x : r) {
            sum += x;
            if (x > 0) {
                win++;
                gp += x;
            } else gl -= x;
        }
        double amx = 0, amn = 0;
        for (double x : mx) amx += x;
        for (double x : mn) amn += x;
        return Json.map("hold", (double) h, "n", (double) n, "win", win * 100 / n, "avg", sum / n * 100, "med", s.get(n / 2) * 100,
                "best", s.get(n - 1) * 100, "worst", s.get(0) * 100, "avg_max", mx.isEmpty() ? null : amx / mx.size() * 100,
                "avg_min", mn.isEmpty() ? null : amn / mn.size() * 100, "pf", gl > 0 ? gp / gl : null);
    }

    // ───────── 공통 조건 추출 ─────────
    /** 후보 항목들 (추출에 쓰는 기본 묶음) */
    static List<Map<String, Object>> candidates() {
        List<Map<String, Object>> l = new ArrayList<>();
        for (double k : new double[]{1.5, 2, 3, 5}) l.add(it("volr", "n", 20, "k", k));
        l.add(it("ma_arr", "p1", 5, "p2", 20, "p3", 0, "dir", "up"));
        l.add(it("ma_arr", "p1", 5, "p2", 20, "p3", 60, "dir", "up"));
        l.add(it("ma_arr", "p1", 5, "p2", 20, "p3", 60, "p4", 120, "dir", "up"));
        l.add(it("ma_arr", "p1", 5, "p2", 20, "p3", 60, "dir", "down"));
        for (int n : new int[]{5, 20, 60, 120}) {
            l.add(it("ma_pos", "n", n, "pos", "above"));
            l.add(it("ma_pos", "n", n, "pos", "below"));
        }
        l.add(it("ma_pos", "n", 20, "pos", "cross_up"));
        for (int w : new int[]{1, 3, 5}) l.add(it("ma_x", "a", 5, "b", 20, "dir", "up", "w", w));
        l.add(it("ma_x", "a", 20, "b", 60, "dir", "up", "w", 5));
        for (double[] g : new double[][]{{95, 100}, {98, 103}, {100, 105}, {105, 110}, {110, 999}}) l.add(it("ma_gap", "n", 20, "min", g[0], "max", g[1] >= 999 ? "" : g[1]));
        for (int n : new int[]{20, 60, 120, 250}) l.add(it("hi", "n", n, "by", "close"));
        l.add(it("lo", "n", 20, "by", "close"));
        for (double b : new double[]{0, 2, 5, 10}) l.add(it("candle", "kind", "bull", "min", b > 0 ? b : ""));
        l.add(it("candle", "kind", "bear"));
        l.add(it("seq", "kind", "bull", "n", 2));
        l.add(it("seq", "kind", "bull", "n", 3));
        l.add(it("seq", "kind", "up", "n", 3));
        l.add(it("seq", "kind", "down", "n", 3));
        l.add(it("gap", "dir", "up", "min", 1));
        l.add(it("gap", "dir", "up", "min", 3));
        for (double[] r : new double[][]{{0, 30}, {30, 50}, {50, 70}, {70, 100}}) l.add(it("rsi", "n", 14, "mode", "range", "min", r[0], "max", r[1]));
        l.add(it("rsi", "n", 14, "mode", "up", "lvl", 30));
        l.add(it("rsi", "n", 14, "mode", "up", "lvl", 50));
        l.add(it("macd", "mode", "sig_up", "w", 1));
        l.add(it("macd", "mode", "sig_up", "w", 3));
        l.add(it("macd", "mode", "above0"));
        l.add(it("macd", "mode", "zero_up", "w", 3));
        l.add(it("stoch", "mode", "range", "min", 0, "max", 20));
        l.add(it("stoch", "mode", "range", "min", 80, "max", 100));
        l.add(it("stoch", "mode", "gc"));
        l.add(it("bb", "mode", "up_break"));
        l.add(it("bb", "mode", "lo_break"));
        l.add(it("bb", "mode", "above_mid"));
        l.add(it("bb", "mode", "width_le", "width", 10));
        l.add(it("bb", "mode", "width_le", "width", 6));
        for (double m : new double[]{2, 5, 10}) l.add(it("chg", "n", 1, "min", m, "max", ""));
        l.add(it("chg", "n", 1, "min", "", "max", -3.0));
        for (double m : new double[]{5, 10}) l.add(it("chg", "n", 5, "min", m, "max", ""));
        l.add(it("chg", "n", 5, "min", "", "max", -5.0));
        for (double a : Mkt.US ? new double[]{} : new double[]{10, 50, 100, 300}) l.add(it("amt", "min", a));
        if (!Mkt.US) for (double[] r : new double[][]{{0, 5000}, {5000, 20000}, {20000, 100000}, {100000, 0}})
            l.add(it("price", "min", r[0] > 0 ? r[0] : "", "max", r[1] > 0 ? r[1] : ""));
        return l;
    }

    static Map<String, Object> it(String t, Object... kv) {
        Map<String, Object> p = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) p.put((String) kv[i], kv[i + 1] instanceof Integer ? (double) (Integer) kv[i + 1] : kv[i + 1]);
        return Json.map("t", t, "p", p, "ago", 0.0);
    }

    public Object[] extract(Map<String, Object> o) {
        List<String> codes = new ArrayList<>();
        for (Object x : Json.arr(o.get("codes"))) {
            String c = Engine.cleanCode(x);
            if (!c.isEmpty() && !codes.contains(c)) codes.add(c);
        }
        if (codes.size() < 2) return new Object[]{false, "종목을 2개 이상 고르세요"};
        String from = Json.s(o.get("from")).replace("-", ""), to = Json.s(o.get("to")).replace("-", "");
        if (!from.matches("\\d{8}") || !to.matches("\\d{8}") || from.compareTo(to) > 0) return new Object[]{false, "분석 기간을 확인하세요"};
        String mode = Json.s(o.get("mode")).isEmpty() ? "start" : Json.s(o.get("mode"));
        int H = Math.max(1, (int) Json.d(o.get("horizon"), 5));
        String ref = Json.s(o.get("ref")).replace("-", "");
        double minSup = Math.max(0.3, Math.min(1, Json.d(o.get("min_support"), 70) / 100));
        return start("ext", "공통 조건 찾기 (" + codes.size() + "종목)", j -> {
            List<String[]> cl = new ArrayList<>();
            for (String c : codes) cl.add(new String[]{c, eng.nameOf(c)});
            List<Bars> bars = loadAll(j, cl, false, 0, from, false);
            j.msg = "계산 중…";
            int N = bars.size();
            int[] refIdx = new int[N];
            List<Object> refs = new ArrayList<>();
            for (int s = 0; s < N; s++) {
                Bars b = bars.get(s);
                int best = -1;
                double bg = -1e9;
                if (mode.equals("date")) {
                    best = b.idxOnOrBefore(ref.matches("\\d{8}") ? ref : to);
                    if (best >= 0 && b.d[best].compareTo(from) < 0) best = -1;
                } else {
                    for (int i = 1; i < b.n() - 1; i++) {
                        String d = b.d[i];
                        if (d.compareTo(from) < 0 || d.compareTo(to) > 0) continue;
                        double hi = 0;
                        for (int q = i + 1; q <= Math.min(b.n() - 1, i + H); q++) hi = Math.max(hi, b.c[q]);
                        double g = b.c[i] > 0 ? hi / b.c[i] - 1 : -1;
                        if (g > bg) {
                            bg = g;
                            best = i;
                        }
                    }
                }
                if (mode.equals("start") && best >= 0) {     // 급등 첫날 = 상승이 시작된 봉 (전날 종가 → 이후 최대 상승이 가장 큰 구간의 첫 봉)
                    if (best + 1 < b.n()) {
                        double hi = 0;
                        for (int q = best + 2; q <= Math.min(b.n() - 1, best + 1 + H); q++) hi = Math.max(hi, b.c[q]);
                        best = best + 1;
                    } else best = -1;
                }
                refIdx[s] = best;
                refs.add(Json.map("code", b.code, "name", b.name, "date", best >= 0 ? b.d[best] : "", "gain", best >= 0 && !mode.equals("date") ? bg * 100 : null,
                        "price", best >= 0 ? b.c[best] : 0));
            }
            List<Map<String, Object>> cands = candidates();
            // 배경: 선택 종목들의 기간 중 다른 날들
            List<int[]> bg = new ArrayList<>();
            for (int s = 0; s < N; s++) {
                Bars b = bars.get(s);
                for (int i = 1; i < b.n(); i++) {
                    String d = b.d[i];
                    if (d.compareTo(from) < 0 || d.compareTo(to) > 0 || Math.abs(i - refIdx[s]) <= 2) continue;
                    bg.add(new int[]{s, i});
                }
            }
            int valid = 0;
            for (int x : refIdx) if (x >= 0) valid++;
            final double floor = Math.max(0.002, bg.isEmpty() ? 0.02 : 1.0 / bg.size());       // 평소 비율 바닥 (0 나눗셈 방지)
            if (valid < 2) throw new Exception("기간 안에서 기준일을 찾지 못했습니다");
            List<Map<String, Object>> rows = new ArrayList<>();
            List<boolean[]> refHit = new ArrayList<>(), bgHit = new ArrayList<>();
            for (Map<String, Object> cd : cands) {
                if (j.cancel) throw new Exception("취소됨");
                boolean[] rh = new boolean[N], bh = new boolean[bg.size()];
                int sup = 0, bs = 0;
                List<Object> who = new ArrayList<>();
                for (int s = 0; s < N; s++) {
                    if (refIdx[s] < 0) continue;
                    rh[s] = item(cd, bars.get(s), refIdx[s]);
                    if (rh[s]) {
                        sup++;
                        who.add(bars.get(s).name);
                    }
                }
                for (int q = 0; q < bg.size(); q++) {
                    bh[q] = item(cd, bars.get(bg.get(q)[0]), bg.get(q)[1]);
                    if (bh[q]) bs++;
                }
                double su = (double) sup / valid, ba = bg.isEmpty() ? 0 : (double) bs / bg.size();
                Map<String, Object> r = Json.map("item", cd, "label", label(cd), "support", su * 100, "base", ba * 100,
                        "lift", su / Math.max(ba, floor), "who", who, "_i", (double) rows.size());
                rows.add(r);
                refHit.add(rh);
                bgHit.add(bh);
            }
            List<Map<String, Object>> sorted = new ArrayList<>(rows);
            Collections.sort(sorted, (a, b) -> {
                boolean pa = Json.d(a.get("support"), 0) >= minSup * 100, pb = Json.d(b.get("support"), 0) >= minSup * 100;
                if (pa != pb) return pa ? -1 : 1;
                return Double.compare(Json.d(b.get("lift"), 0) * Math.sqrt(Json.d(b.get("support"), 0)), Json.d(a.get("lift"), 0) * Math.sqrt(Json.d(a.get("support"), 0)));
            });
            // 욕심쟁이 조합: 지지율 유지하며 lift 가 가장 커지는 항목 추가 (같은 종류는 한 번만)
            List<Integer> pick = new ArrayList<>();
            boolean[] curR = new boolean[N], curB = new boolean[bg.size()];
            Arrays.fill(curR, true);
            Arrays.fill(curB, true);
            for (int s = 0; s < N; s++) if (refIdx[s] < 0) curR[s] = false;
            double curLift = 1, curScore = 0;
            Set<String> usedT = new HashSet<>();
            for (int step = 0; step < 5; step++) {
                int bi = -1;
                double bl = 0, bsc = curScore * 1.03 + 1e-9;
                boolean[] bR = null, bB = null;
                for (Map<String, Object> r : sorted) {
                    int ix = (int) Json.d(r.get("_i"), 0);
                    String t = Json.s(Json.obj(r.get("item")).get("t"));
                    if (usedT.contains(t) || Json.d(r.get("support"), 0) < minSup * 100) continue;
                    boolean[] nR = new boolean[N], nB = new boolean[bg.size()];
                    int s1 = 0, s2 = 0;
                    for (int s = 0; s < N; s++) if (nR[s] = curR[s] && refHit.get(ix)[s]) s1++;
                    for (int q = 0; q < bg.size(); q++) if (nB[q] = curB[q] && bgHit.get(ix)[q]) s2++;
                    double su = (double) s1 / valid, ba = bg.isEmpty() ? 0 : (double) s2 / bg.size();
                    if (su < minSup) continue;
                    double lf = su / Math.max(ba, floor), sc = su * Math.log(1 + lf);    // 지지율 × log(배수) 가 가장 커지게
                    if (lf > curLift * 1.05 && sc > bsc) {
                        bsc = sc;
                        bl = lf;
                        bi = ix;
                        bR = nR;
                        bB = nB;
                    }
                }
                if (bi < 0) break;
                pick.add(bi);
                usedT.add(Json.s(Json.obj(rows.get(bi).get("item")).get("t")));
                curR = bR;
                curB = bB;
                curLift = bl;
                curScore = bsc;
            }
            List<Object> items = new ArrayList<>();
            List<String> ids = new ArrayList<>();
            for (int k = 0; k < pick.size(); k++) {
                Map<String, Object> cd = new LinkedHashMap<>(Json.obj(rows.get(pick.get(k)).get("item")));
                String id = String.valueOf((char) ('A' + k));
                cd.put("id", id);
                ids.add(id);
                items.add(cd);
            }
            int s1 = 0, s2 = 0;
            for (boolean x : curR) if (x) s1++;
            for (boolean x : curB) if (x) s2++;
            Map<String, Object> combo = pick.isEmpty() ? null : Json.map("items", items, "expr", String.join(" and ", ids),
                    "support", (double) s1 / valid * 100, "base", bg.isEmpty() ? 0 : (double) s2 / bg.size() * 100,
                    "lift", ((double) s1 / valid) / Math.max(bg.isEmpty() ? 0 : (double) s2 / bg.size(), floor));
            List<Object> top = new ArrayList<>();
            for (int k = 0; k < Math.min(30, sorted.size()); k++) {
                Map<String, Object> r = new LinkedHashMap<>(sorted.get(k));
                r.remove("_i");
                top.add(r);
            }
            j.msg = pick.isEmpty() ? "공통 조합을 못 찾음 (지지율 기준을 낮춰 보세요)" : "공통 조건 " + pick.size() + "개 찾음";
            return Json.map("refs", refs, "top", top, "combo", combo, "valid", (double) valid, "bg", (double) bg.size(),
                    "mode", mode, "horizon", (double) H, "min_support", minSup * 100, "from", from, "to", to);
        });
    }

    // ═════════════════ 엑셀 / 내보내기 ═════════════════
    public Object[] btExcel() {
        Map<String, Object> b = lastBt;
        if (b == null) return new Object[]{false, "먼저 검증을 실행하세요"};
        try {
            Xlsx x = new Xlsx();
            List<Object> H = Json.arr(b.get("holds"));
            List<Object[]> rows = new ArrayList<>();
            for (Object o : Json.arr(b.get("stats"))) {
                Map<String, Object> s = Json.obj(o);
                rows.add(new Object[]{(int) Json.d(s.get("hold"), 0) + ("m".equals(Json.s(Json.obj(b.get("f")).get("tf"))) ? "봉" : "일"), Json.d(s.get("n"), 0),
                        P(s.get("win")), P(s.get("avg")), P(s.get("med")), P(s.get("best")), P(s.get("worst")), P(s.get("avg_max")), P(s.get("avg_min"))});
            }
            x.sheet("요약", "조건식 검증 · " + Json.s(Json.obj(b.get("f")).get("name")) + " · " + b.get("from") + "~" + b.get("to"),
                    new String[]{"보유", "신호 수", "승률", "평균", "중앙값", "최고", "최저", "평균 최대상승", "평균 최대하락"}, rows, new double[]{8, 9, 9, 9, 9, 9, 9, 12, 12});
            List<Object[]> sr = new ArrayList<>();
            String[] hd = new String[5 + H.size()];
            hd[0] = "날짜";
            hd[1] = "종목코드";
            hd[2] = "종목명";
            hd[3] = "진입가";
            for (int k = 0; k < H.size(); k++) hd[4 + k] = (int) Json.d(H.get(k), 0) + (k == 0 ? "봉/일 수익" : "");
            hd[4 + H.size()] = "최대상승(대표)";
            for (Object o : Json.arr(b.get("signals"))) {
                Map<String, Object> s = Json.obj(o);
                Object[] r = new Object[5 + H.size()];
                r[0] = Json.s(s.get("date"));
                r[1] = Json.s(s.get("code"));
                r[2] = Json.s(s.get("name"));
                r[3] = new Xlsx.Won(Json.d(s.get("entry"), 0), false);
                List<Object> rr = Json.arr(s.get("rets"));
                for (int k = 0; k < H.size(); k++) r[4 + k] = k < rr.size() ? P(rr.get(k)) : null;
                r[4 + H.size()] = P(s.get("max"));
                sr.add(r);
            }
            double[] w = new double[hd.length];
            Arrays.fill(w, 10);
            w[2] = 16;
            x.sheet("신호", "검색된 신호 (" + sr.size() + "건)", hd, sr, w);
            List<Object[]> ex = new ArrayList<>();
            for (String l : heroGuide(Json.obj(b.get("f"))).split("\n")) ex.add(new Object[]{l});
            x.sheet("조건식", "조건식 · 영웅문 안내", new String[]{"내용"}, ex, new double[]{100});
            return new Object[]{true, "", x.build(), "조건식검증_" + Trader.today() + ".xlsx"};
        } catch (Exception e) {
            return new Object[]{false, "엑셀 실패: " + e.getMessage()};
        }
    }

    static Object P(Object v) {
        return v == null ? null : new Xlsx.Pct(Json.d(v, 0));
    }

    // ═════════════════ 저장 · 목록 ═════════════════
    public List<Object> list() {
        synchronized (cfg.lock) {
            List<Object> out = new ArrayList<>();
            for (Object o : Json.arr(Json.copy(cfg.data.get("formulas")))) {
                Map<String, Object> f = Json.obj(o);
                List<Object> labels = new ArrayList<>();
                for (Object x : Json.arr(f.get("items"))) labels.add(Json.s(Json.obj(x).get("id")) + ". " + label(Json.obj(x)));
                f.put("labels", labels);
                Map<String, Object> st = liveState.get(Json.s(f.get("id")));
                if (st != null) f.put("state", st);
                out.add(f);
            }
            return out;
        }
    }

    public Object[] save(Map<String, Object> f) {
        try {
            String nm = Json.s(f.get("name")).trim();
            if (nm.isEmpty()) return new Object[]{false, "조건식 이름을 넣으세요"};
            if (nm.length() > 30) return new Object[]{false, "이름은 30자까지"};
            compile(f);
            String id = Json.s(f.get("id")).trim();
            synchronized (cfg.lock) {
                List<Object> l = Json.arr(cfg.data.get("formulas"));
                if (!(cfg.data.get("formulas") instanceof List)) cfg.data.put("formulas", l = new ArrayList<>());
                for (Object o : l) {
                    Map<String, Object> x = Json.obj(o);
                    if (nm.equals(Json.s(x.get("name"))) && !id.equals(Json.s(x.get("id")))) return new Object[]{false, "같은 이름이 있습니다"};
                }
                Map<String, Object> keep = Json.map("id", id.isEmpty() ? "f" + Long.toString(System.currentTimeMillis(), 36) : id, "name", nm,
                        "tf", "m".equals(Json.s(f.get("tf"))) ? "m" : "d", "tic", Math.max(1, Json.d(f.get("tic"), 5)),
                        "items", f.get("items"), "expr", Json.s(f.get("expr")).trim(), "memo", Json.s(f.get("memo")),
                        "live", Json.b(f.get("live")), "buy", Json.b(f.get("buy")),
                        "universe", f.get("universe") == null ? Json.map("kind", "top", "n", 300.0) : f.get("universe"),
                        "interval", Math.max(1, Json.d(f.get("interval"), 10)), "updated", Trader.today());
                boolean rep = false;
                for (int i = 0; i < l.size(); i++)
                    if (Json.s(Json.obj(l.get(i)).get("id")).equals(keep.get("id"))) {
                        Map<String, Object> old = Json.obj(l.get(i));
                        if (!f.containsKey("live")) keep.put("live", old.get("live"));
                        if (!f.containsKey("buy")) keep.put("buy", old.get("buy"));
                        l.set(i, keep);
                        rep = true;
                    }
                if (!rep) l.add(keep);
                cfg.save();
                return new Object[]{true, "조건식 저장: " + nm, keep};
            }
        } catch (Exception e) {
            return new Object[]{false, e.getMessage()};
        }
    }

    public Object[] delete(String id) {
        synchronized (cfg.lock) {
            List<Object> l = Json.arr(cfg.data.get("formulas"));
            String nm = "";
            for (int i = l.size() - 1; i >= 0; i--)
                if (id.equals(Json.s(Json.obj(l.get(i)).get("id")))) {
                    nm = Json.s(Json.obj(l.get(i)).get("name"));
                    l.remove(i);
                }
            cfg.save();
            if (!nm.isEmpty()) dropLive(id, nm);
            return new Object[]{!nm.isEmpty(), nm.isEmpty() ? "없는 조건식" : "삭제: " + nm};
        }
    }

    public Object[] setFlags(String id, Map<String, Object> b) {
        synchronized (cfg.lock) {
            for (Object o : Json.arr(cfg.data.get("formulas"))) {
                Map<String, Object> f = Json.obj(o);
                if (!id.equals(Json.s(f.get("id")))) continue;
                for (String k : new String[]{"live", "buy"}) if (b.containsKey(k)) f.put(k, Json.b(b.get(k)));
                if (b.containsKey("interval")) f.put("interval", Math.max(1, Json.d(b.get("interval"), 10)));
                if (b.containsKey("universe")) f.put("universe", b.get("universe"));
                cfg.save();
                if (!Json.b(f.get("live"))) dropLive(id, Json.s(f.get("name")));
                else nextAt.remove(id);
                return new Object[]{true, Json.s(f.get("name")) + (Json.b(f.get("live")) ? " 실시간 감시 켬" : " 감시 끔")
                        + (Json.b(f.get("buy")) ? " · 자동매수" : "")};
            }
        }
        return new Object[]{false, "없는 조건식"};
    }

    /** 가져오기: {formulas:[…]} 또는 조건식 하나 */
    public Object[] importJson(String text) {
        try {
            Object o = Json.parse(text.trim());
            List<Object> l = new ArrayList<>();
            Map<String, Object> m = Json.obj(o);
            if (o instanceof List) l = Json.arr(o);
            else if (m.containsKey("formulas")) l = Json.arr(m.get("formulas"));
            else l.add(m);
            int n = 0;
            List<String> err = new ArrayList<>();
            for (Object x : l) {
                Map<String, Object> f = new LinkedHashMap<>(Json.obj(x));
                f.remove("id");
                f.put("live", false);
                f.put("buy", false);
                String base = Json.s(f.get("name")).trim();
                if (base.isEmpty()) base = "가져온 조건식";
                String nm = base;
                for (int k = 2; exists(nm); k++) nm = base + " (" + k + ")";
                f.put("name", nm);
                Object[] r = save(f);
                if ((Boolean) r[0]) n++;
                else err.add(nm + ": " + r[1]);
            }
            return new Object[]{n > 0, n + "개 가져옴" + (err.isEmpty() ? "" : " · 실패 " + String.join(", ", err))};
        } catch (Exception e) {
            return new Object[]{false, "파일 형식이 올바르지 않습니다: " + e.getMessage()};
        }
    }

    private boolean exists(String nm) {
        synchronized (cfg.lock) {
            for (Object o : Json.arr(cfg.data.get("formulas"))) if (nm.equals(Json.s(Json.obj(o).get("name")))) return true;
        }
        return false;
    }

    public Map<String, Object> exportJson(String id) {
        List<Object> out = new ArrayList<>();
        for (Object o : list()) {
            Map<String, Object> f = Json.obj(o);
            if (!id.isEmpty() && !id.equals(Json.s(f.get("id")))) continue;
            f.remove("labels");
            f.remove("state");
            f.remove("live");
            f.remove("buy");
            out.add(f);
        }
        return Json.map("app", "StockAlert", "kind", "formulas", "market", Mkt.US ? "US" : "KR", "version", AppCore.VERSION,
                "exported", Trader.today(), "formulas", out);
    }

    Map<String, Object> byId(String id) {
        for (Object o : list()) if (id.equals(Json.s(Json.obj(o).get("id")))) return Json.obj(o);
        return null;
    }

    // ═════════════════ 앱 조건식 실시간 감시 ═════════════════
    static String group(String name) {
        return "🛠 " + name;
    }

    private final Map<String, Long> nextAt = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> liveHits = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> liveState = new ConcurrentHashMap<>();
    private String liveDay = "";

    /** 자동매수 대상인가 (Trader.slotBuy 에서) */
    public boolean buyOn(String cond) {
        if (!cond.startsWith("🛠 ")) return false;
        synchronized (cfg.lock) {
            for (Object o : Json.arr(cfg.data.get("formulas"))) {
                Map<String, Object> f = Json.obj(o);
                if (group(Json.s(f.get("name"))).equals(cond)) return Json.b(f.get("live")) && Json.b(f.get("buy"));
            }
        }
        return false;
    }

    private void dropLive(String id, String name) {
        Set<String> h = liveHits.remove(id);
        liveState.remove(id);
        if (h != null) for (String c : h) eng.appCond(group(name), c, null, 0, 0);
    }

    private boolean sessionOpen() {
        if (Trader.ANYTIME) return true;
        if (!Mkt.weekday()) return false;
        if (Mkt.US) return Mkt.tradable(true);
        return Mkt.between("09:00", "15:30");
    }

    private void liveLoop() {
        while (true) {
            try {
                Thread.sleep(15_000);
                if (!eng.running || !eng.connected) continue;
                String today = Trader.today();
                if (!today.equals(liveDay)) {         // 날이 바뀌면 첫 검색부터 다시 (첫 검색 = 초기 목록)
                    liveDay = today;
                    liveHits.clear();
                }
                if (!sessionOpen()) continue;
                Job cur = job;
                for (Object o : list()) {
                    Map<String, Object> f = Json.obj(o);
                    if (!Json.b(f.get("live"))) continue;
                    String id = Json.s(f.get("id"));
                    long now = System.currentTimeMillis();
                    Long due = nextAt.get(id);
                    if (due != null && now < due) continue;
                    if (cur != null && !cur.finished) break;          // 큰 작업 중에는 쉬기
                    nextAt.put(id, now + (long) (Math.max(1, Json.d(f.get("interval"), 10)) * 60_000L));
                    scanLive(f);
                }
            } catch (InterruptedException e) {
                return;
            } catch (Exception e) {
                Logx.add("🛠 실시간 검색 오류: " + e.getMessage(), "debug");
            }
        }
    }

    private void scanLive(Map<String, Object> f) throws Exception {
        Compiled c = compile(f);
        String id = Json.s(f.get("id")), g = group(c.name);
        List<String> notes = new ArrayList<>();
        Map<String, Object> u = Json.obj(f.get("universe"));
        List<String[]> codes = universe(u, notes);
        if (c.minute && codes.size() > 100) codes = codes.subList(0, 100);
        long t0 = System.currentTimeMillis();
        Set<String> hits = new LinkedHashSet<>();
        Map<String, double[]> px = new HashMap<>();
        int checked = 0;
        for (String[] cd : codes) {
            try {
                Bars b = c.minute ? minute(cd[0], c.tic, true) : daily(cd[0], null, true);
                checked++;
                int i = b.n() - 1;
                if (i >= 1 && eval(c, b, i)) {
                    hits.add(cd[0]);
                    px.put(cd[0], new double[]{b.c[i], b.c[i - 1] > 0 ? (b.c[i] / b.c[i - 1] - 1) * 100 : 0});
                }
            } catch (Exception ignored) {
            }
        }
        Set<String> prev = liveHits.get(id);
        boolean first = prev == null;
        if (first) prev = new HashSet<>();
        int in = 0, out = 0;
        for (String cd : hits)
            if (!prev.contains(cd)) {
                eng.appCond(g, cd, first ? "init" : "real", px.get(cd)[0], px.get(cd)[1]);
                in++;
            }
        for (String cd : prev)
            if (!hits.contains(cd)) {
                eng.appCond(g, cd, null, 0, 0);
                out++;
            }
        liveHits.put(id, hits);
        liveState.put(id, Json.map("at", Trader.hms(), "hits", (double) hits.size(), "checked", (double) checked,
                "sec", (double) ((System.currentTimeMillis() - t0) / 1000), "note", notes.isEmpty() ? "" : notes.get(0)));
        Logx.add("🛠 [" + c.name + "] 검색 " + checked + "종목 → " + hits.size() + "종목" + (first ? " (첫 검색)" : " · 편입 " + in + " · 이탈 " + out), first || in > 0 ? "info" : "debug");
    }
}
