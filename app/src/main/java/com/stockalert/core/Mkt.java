package com.stockalert.core;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 시장 구분 (국내 / 미국) — 앱마다 한 번 정해짐.
 *
 * 미국주식(키움 REST, 2026-07 오픈):
 *  - REST: /api/us/{stkinfo,mrkcond,chart,ordr,acnt}  (모의: mockapi.kiwoom.com)
 *  - WebSocket: wss://…:10000/api/us/websocket
 *    조건검색 GCNSRLST / GCNSRREQ / GCNSRCLR, 실시간 FE(체결) FT(10호가) S2(조건 편입·이탈)
 *    REG item 은 {"jmcode":"NVDA","stex_tp":"ND"} 형태
 *  - 거래소 stex_tp: ND 나스닥, NY 뉴욕, NA 아멕스
 *
 * 미국 시간: 뉴욕시간(ET) 기준. 하루(거래일)는 ET 20:00 에 시작한다.
 *  - 주간거래 20:00~03:45 ET (한국 오전 9~10시 ~ 오후 4:45~5:45)  — 지정가만
 *  - 정규장  09:30~16:00 ET (한국 밤 10:30~11:30 ~ 새벽 5~6시)
 *  "세션 분"(sm) = ET 20:00 부터 흐른 분 → 자정을 넘어도 크기 비교가 됨
 */
public final class Mkt {
    public static volatile boolean US = false;

    private Mkt() {
    }

    static final TimeZone KST = TimeZone.getTimeZone("Asia/Seoul");
    static final TimeZone ET = TimeZone.getTimeZone("America/New_York");

    /** 시장 시간대 (국내 KST / 미국 ET) */
    public static TimeZone tz() {
        return US ? ET : KST;
    }

    public static String name() {
        return US ? "미국" : "국내";
    }

    // ───────── 시간 ─────────
    /** 거래일 기준 시각 (미국은 ET+4시간 → 20:00 ET 가 00:00) */
    private static Date shifted() {
        long now = System.currentTimeMillis();
        return new Date(US ? now + 4 * 3600_000L : now);
    }

    static String fmt(String p, Date d, TimeZone z) {
        SimpleDateFormat f = new SimpleDateFormat(p, Locale.KOREA);
        f.setTimeZone(z);
        return f.format(d);
    }

    /** 거래일 yyyyMMdd */
    public static String day() {
        return fmt("yyyyMMdd", shifted(), tz());
    }

    /** 시장 현지 시각 HH:mm */
    public static String hhmm() {
        return fmt("HH:mm", new Date(), tz());
    }

    public static String hms() {
        return fmt("HH:mm:ss", new Date(), tz());
    }

    /** 거래일이 평일인가 */
    public static boolean weekday() {
        Calendar c = Calendar.getInstance(tz());
        c.setTime(shifted());
        int d = c.get(Calendar.DAY_OF_WEEK);
        return d != Calendar.SATURDAY && d != Calendar.SUNDAY;
    }

    /** "HH:mm" → 세션 분 (국내는 그냥 분) */
    public static int sm(String hm) {
        if (hm == null || hm.length() < 4) return -1;
        try {
            int i = hm.indexOf(':');
            int h = Integer.parseInt(hm.substring(0, i).trim()), m = Integer.parseInt(hm.substring(i + 1, i + 3));
            int x = h * 60 + m;
            return US ? ((x - 20 * 60) % 1440 + 1440) % 1440 : x;
        } catch (Exception e) {
            return -1;
        }
    }

    public static int nowSm() {
        return sm(hhmm());
    }

    /** now ∈ [a, b) (세션 분 기준) */
    public static boolean between(String a, String b) {
        int n = nowSm();
        return n >= sm(a) && n < sm(b);
    }

    /** 지금이 hm 이후인가 (세션 분 기준) */
    public static boolean after(String hm) {
        return nowSm() >= sm(hm);
    }

    // 미국 세션 (ET)
    static final String DAY_ST = "20:00", DAY_EN = "03:45", REG_ST = "09:30", REG_EN = "16:00";

    /** 지금 장 구분: day(주간거래) / reg(정규장) / pre / after / closed  (국내: reg / closed) */
    public static String session() {
        if (!weekday()) return "closed";
        if (!US) return between("09:00", "15:30") ? "reg" : "closed";
        if (between(DAY_ST, DAY_EN)) return "day";
        if (between(DAY_EN, REG_ST)) return "pre";
        if (between(REG_ST, REG_EN)) return "reg";
        return "after";
    }

    public static String sessionName(String s) {
        switch (s) {
            case "day": return "주간거래";
            case "reg": return "정규장";
            case "pre": return "프리마켓";
            case "after": return "애프터마켓";
            default: return "장 마감";
        }
    }

    /** 주문 가능한 장인가 (미국: 정규장 + (설정 시) 주간거래) */
    public static boolean tradable(boolean allowDay) {
        String s = session();
        return "reg".equals(s) || (US && allowDay && "day".equals(s));
    }

    /** 한국시간 HH:mm */
    public static String kst(Date d) {
        return fmt("HH:mm", d, KST);
    }

    /** ET "HH:mm" 을 오늘 기준 한국시간 "HH:mm" 으로 */
    public static String etToKst(String hm) {
        try {
            Calendar c = Calendar.getInstance(ET);
            int i = hm.indexOf(':');
            c.set(Calendar.HOUR_OF_DAY, Integer.parseInt(hm.substring(0, i)));
            c.set(Calendar.MINUTE, Integer.parseInt(hm.substring(i + 1)));
            return kst(c.getTime());
        } catch (Exception e) {
            return "";
        }
    }

    /** 오늘(시장) 날짜의 HH:mm 시각 → epoch ms (국내 장 시작 등) */
    public static long todayAt(int h, int m) {
        Calendar c = Calendar.getInstance(tz());
        c.set(Calendar.HOUR_OF_DAY, h);
        c.set(Calendar.MINUTE, m);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    /** 오늘 거래일 시작 (국내 09:00 / 미국 전날 20:00 ET) */
    public static long dayStartMs() {
        if (!US) return todayAt(9, 0);
        long now = System.currentTimeMillis();
        return now - (long) nowSmExact(now) * 60_000L;
    }

    private static double nowSmExact(long now) {
        Calendar c = Calendar.getInstance(ET);
        c.setTimeInMillis(now);
        int x = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE);
        return ((x - 20 * 60) % 1440 + 1440) % 1440 + c.get(Calendar.SECOND) / 60.0 + c.get(Calendar.MILLISECOND) / 60000.0;
    }

    /** 이번 거래일의 HH:mm 시각 → epoch ms */
    public static long atHm(String hm) {
        int x = sm(hm);
        if (x < 0) return 0;
        if (!US) return todayAt(x / 60, x % 60);
        return dayStartMs() + x * 60_000L;
    }

    /** 정규장 시작 시각 HH:mm (지역 시각) */
    public static String openHm() {
        return US ? REG_ST : "09:00";
    }

    public static String closeHm() {
        return US ? REG_EN : "15:30";
    }

    // ───────── 돈 / 가격 ─────────
    /** 가격 표시 (단위 없음) */
    public static String px(double p) {
        if (US) return Math.abs(p) >= 1 || p == 0 ? String.format(Locale.US, "%,.2f", p) : String.format(Locale.US, "%,.4f", p);
        return Math.abs(p) >= 100 ? String.format(Locale.KOREA, "%,.0f", p) : String.format(Locale.KOREA, "%,.2f", p);
    }

    /** 금액 표시 (단위 포함): 12,300원 / $123.45 */
    public static String money(double v) {
        if (US) {
            double a = Math.abs(v);
            String t = String.format(Locale.US, a < 1 && a > 0 ? "%,.4f" : "%,.2f", a);
            if (a < 1) while (t.endsWith("0") && t.length() - t.indexOf('.') > 3) t = t.substring(0, t.length() - 1);
            return (v < 0 ? "-$" : "$") + t;
        }
        return String.format(Locale.KOREA, "%,.0f", v) + "원";
    }

    public static String unit() {
        return US ? "달러" : "원";
    }

    /** 주문 가격 맞추기: 미국 $1 이상 0.01, 미만 0.0001 / 국내 정수 */
    public static double roundPx(double p, boolean up) {
        if (p <= 0) return 0;
        double t = US ? (p >= 1 ? 0.01 : 0.0001) : 1;
        double k = p / t;
        k = up ? Math.ceil(k - 1e-9) : Math.floor(k + 1e-9);
        double r = k * t;
        return US ? Math.round(r * 10000) / 10000.0 : r;
    }

    public static String pxStr(double p) {
        if (!US) return String.valueOf((long) p);
        return p >= 1 ? String.format(Locale.US, "%.2f", p) : String.format(Locale.US, "%.4f", p);
    }

    // ───────── 종목코드 · 거래소 ─────────
    private static final Map<String, String> EX = new ConcurrentHashMap<>();

    public static void learn(String code, String ex) {
        if (code == null || ex == null) return;
        ex = ex.trim().toUpperCase(Locale.ROOT);
        if (ex.equals("ND") || ex.equals("NY") || ex.equals("NA")) EX.put(code, ex);
    }

    public static boolean knows(String code) {
        return EX.containsKey(code);
    }

    /** 거래소 (모르면 ND 나스닥) */
    public static String ex(String code) {
        String e = EX.get(code);
        return e == null ? "ND" : e;
    }

    public static String exName(String e) {
        switch (e == null ? "" : e) {
            case "ND": return "나스닥";
            case "NY": return "뉴욕";
            case "NA": return "아멕스";
            default: return "";
        }
    }

    /** 실시간 REG item 목록 */
    public static List<Object> items(Collection<String> codes) {
        List<Object> out = new ArrayList<>();
        for (String c : codes) out.add(US ? Json.map("jmcode", c, "stex_tp", ex(c)) : c);
        return out;
    }

    // ───────── 키움 이름표 ─────────
    public static String wsPath() {
        return US ? "/api/us/websocket" : "/api/dostk/websocket";
    }

    /** 조건검색 trnm (미국은 앞에 G) */
    public static String tr(String t) {
        return US ? "G" + t : t;
    }

    /** 받은 trnm 을 국내 이름으로 */
    public static String trIn(String t) {
        if ("GCNSRLT".equals(t) || "GCNSRLST".equals(t)) return "CNSRLST";     // 명세 설명엔 GCNSRLT, 예시엔 GCNSRLST
        if (t != null && t.startsWith("GCNSR")) return t.substring(1);
        return t;
    }

    /** 실시간 type 을 국내 이름으로 (FE→0B, FT→0D, S2→02) */
    public static String realIn(String t) {
        if (!US) return t;
        switch (t) {
            case "FE": return "0B";
            case "FT": return "0D";
            case "S2": return "02";
            default: return t;
        }
    }

    public static String realOut(String t) {
        if (!US) return t;
        switch (t) {
            case "0B": return "FE";
            case "0D": return "FT";
            default: return t;
        }
    }

    /** 미국 "지수": 지수 시세 TR 이 없어 대표 ETF 로 대신함 */
    public static final String[][] US_INDEX = {{"SPY", "S&P500", "NY"}, {"QQQ", "나스닥100", "ND"}, {"DIA", "다우", "NY"}};
    public static final String[][] KR_INDEX = {{"001", "코스피"}, {"101", "코스닥"}};

    public static String[][] indexes() {
        if (US) for (String[] i : US_INDEX) learn(i[0], i[2]);
        return US ? US_INDEX : KR_INDEX;
    }

    public static boolean isIndex(String code) {
        for (String[] i : indexes()) if (i[0].equals(code)) return true;
        return false;
    }
}
